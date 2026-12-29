package org.cj.server.realtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;

import jakarta.websocket.ContainerProvider;
import jakarta.websocket.WebSocketContainer;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.messaging.converter.MappingJackson2MessageConverter;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.socket.messaging.WebSocketStompClient;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Full-stack tests for M5 real-time. These drive a <b>real</b> STOMP client over a <b>real</b>
 * WebSocket against a running server, because the thing under test is exactly what a browser
 * does: connect, prove who you are, subscribe to a board, receive other people's changes.
 * Asserting that {@code BoardEventBroadcaster} calls a mock template would test the wiring
 * diagram rather than the wiring.
 *
 * <p>The REST half still goes through MockMvc, which shares this application context — so a
 * MockMvc write really does publish through the real event listener into the real broker and
 * out to the socket. Only the transport differs.
 *
 * <p>Two properties get equal billing here, and the second is the one that bites: changes
 * must <b>reach members</b>, and they must <b>not reach anyone else</b>. A live feed that
 * ignores the permission model is a worse leak than a missing endpoint, because nothing in the
 * REST tests would ever catch it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
class RealtimeIntegrationTest {

    @LocalServerPort
    int port;

    @Autowired
    MockMvc mvc;

    @Autowired
    ObjectMapper om;

    @Autowired
    org.cj.server.auth.repository.UserRepository users;

    @Autowired
    org.cj.server.auth.service.JwtService jwt;

    /** How long to wait for a message that should arrive. Generous: failure here is a hang. */
    private static final long EXPECT_TIMEOUT_MS = 5_000;

    /** How long to wait to be convinced a message will *not* arrive. */
    private static final long SILENCE_TIMEOUT_MS = 800;

    // ---------------------------------------------------------------- fixtures

    private record TestUser(String id, String token, String email) {}

    private TestUser newUser() {
        String email = "rt-" + UUID.randomUUID() + "@example.com";
        org.cj.server.auth.entity.User u =
                users.save(org.cj.server.auth.entity.User.createOAuth(email, "Ada", null));
        return new TestUser(u.getId().toString(), jwt.issueAccessToken(u), email);
    }

    private MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder b, TestUser user) {
        return b.header("Authorization", "Bearer " + user.token());
    }

    private JsonNode json(String body) throws Exception {
        return om.readTree(body);
    }

    private String createBoard(TestUser owner, String name) throws Exception {
        return json(mvc.perform(auth(post("/api/boards"), owner)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).get("id").asText();
    }

    private String createColumn(TestUser user, String boardId, String title) throws Exception {
        return json(mvc.perform(auth(post("/api/boards/" + boardId + "/columns"), user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"" + title + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).get("id").asText();
    }

    private String createCard(TestUser user, String columnId, String title) throws Exception {
        return json(mvc.perform(auth(post("/api/columns/" + columnId + "/cards"), user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"" + title + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).get("id").asText();
    }

    private void invite(TestUser owner, String boardId, TestUser invitee, String role) throws Exception {
        mvc.perform(auth(post("/api/boards/" + boardId + "/invites"), owner)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + invitee.email() + "\",\"role\":\"" + role + "\"}"))
                .andExpect(status().isCreated());
    }

    // ---------------------------------------------------------------- socket plumbing

    private WebSocketStompClient stompClient() {
        // A browser takes a frame of any size; Tomcat's client buffers 8 KB unless told otherwise,
        // and a re-spaced column's ranks are larger than that.
        WebSocketContainer container = ContainerProvider.getWebSocketContainer();
        container.setDefaultMaxTextMessageBufferSize(256 * 1024);
        WebSocketStompClient client = new WebSocketStompClient(new StandardWebSocketClient(container));
        // Jackson, and frames are taken as an untyped JsonNode: the assertions then read the
        // JSON a browser would actually receive, field names and all, instead of a Java object
        // that a shared DTO class could quietly keep in agreement with itself.
        //
        // Note this must be a converter that accepts application/json — the default
        // StringMessageConverter handles text/plain only and drops every board event on the
        // floor without a word.
        client.setMessageConverter(new MappingJackson2MessageConverter());
        return client;
    }

    /** Open an authenticated STOMP session, the way the frontend will. */
    private StompSession connect(TestUser user) throws Exception {
        return connectWithToken("Bearer " + user.token());
    }

    private StompSession connectWithToken(String authorizationHeader) throws Exception {
        StompHeaders connectHeaders = new StompHeaders();
        if (authorizationHeader != null) {
            connectHeaders.add("Authorization", authorizationHeader);
        }
        return stompClient().connectAsync(
                        "ws://localhost:" + port + "/ws",
                        new WebSocketHttpHeaders(),
                        connectHeaders,
                        new StompSessionHandlerAdapter() {})
                .get(5, TimeUnit.SECONDS);
    }

    /**
     * Subscribe to a board's topic and return a queue of the events that arrive on it.
     *
     * <p>The sleep is load-bearing, not superstition: {@code subscribe} only puts a SUBSCRIBE
     * frame on the wire and returns, so without a pause the REST write below could be
     * broadcast before the server has registered the subscription — and the test would fail
     * on a race that never happens in a real session (where a user opens a board and then
     * things happen to it).
     */
    private BlockingQueue<JsonNode> subscribe(StompSession session, String boardId) throws Exception {
        BlockingQueue<JsonNode> received = new LinkedBlockingQueue<>();
        session.subscribe("/topic/board/" + boardId, new StompFrameHandler() {
            @Override
            public Type getPayloadType(StompHeaders headers) {
                return JsonNode.class;
            }

            @Override
            public void handleFrame(StompHeaders headers, Object payload) {
                received.add((JsonNode) payload);
            }
        });
        Thread.sleep(400);
        return received;
    }

    /**
     * The next <em>domain</em> event, skipping PRESENCE frames. Presence (M6) is broadcast on the
     * same topic whenever someone subscribes or leaves, so a test watching for card/column/member
     * changes must look past it — the assertion is about what a mutation announces, not about who
     * happens to be viewing.
     */
    private JsonNode nextEvent(BlockingQueue<JsonNode> queue) throws Exception {
        long deadline = System.currentTimeMillis() + EXPECT_TIMEOUT_MS;
        for (;;) {
            long remaining = deadline - System.currentTimeMillis();
            JsonNode event = remaining > 0 ? queue.poll(remaining, TimeUnit.MILLISECONDS) : null;
            assertThat(event).as("expected a board event but the topic stayed silent").isNotNull();
            if (!isPresence(event)) {
                return event;
            }
        }
    }

    /** The next PRESENCE event, skipping any domain frames. */
    private JsonNode nextPresence(BlockingQueue<JsonNode> queue) throws Exception {
        return nextPresence(queue, EXPECT_TIMEOUT_MS);
    }

    private JsonNode nextPresence(BlockingQueue<JsonNode> queue, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        for (;;) {
            long remaining = deadline - System.currentTimeMillis();
            JsonNode event = remaining > 0 ? queue.poll(remaining, TimeUnit.MILLISECONDS) : null;
            assertThat(event).as("expected a PRESENCE event but the topic stayed silent").isNotNull();
            if (isPresence(event)) {
                return event;
            }
        }
    }

    /** No <em>domain</em> event may arrive; PRESENCE noise is ignored. */
    private void assertSilent(BlockingQueue<JsonNode> queue) throws Exception {
        long deadline = System.currentTimeMillis() + SILENCE_TIMEOUT_MS;
        for (;;) {
            long remaining = deadline - System.currentTimeMillis();
            JsonNode event = remaining > 0 ? queue.poll(remaining, TimeUnit.MILLISECONDS) : null;
            if (event == null) {
                return; // stayed silent of domain events for the whole window
            }
            assertThat(event.get("type").asText())
                    .as("expected no domain event to arrive")
                    .isEqualTo("PRESENCE");
        }
    }

    private boolean isPresence(JsonNode event) {
        return event.get("type").asText().equals("PRESENCE");
    }

    /** The user ids in a PRESENCE event's payload. */
    private List<String> viewerIds(JsonNode presence) {
        List<String> ids = new ArrayList<>();
        presence.get("payload").forEach(v -> ids.add(v.get("userId").asText()));
        return ids;
    }

    // ---------------------------------------------------------------- delivery

    @Test
    void memberReceivesCardLifecycleEventsFromAnotherUser() throws Exception {
        TestUser owner = newUser();
        TestUser editor = newUser();
        String boardId = createBoard(owner, "Live");
        String columnId = createColumn(owner, boardId, "To Do");
        invite(owner, boardId, editor, "EDITOR");

        StompSession session = connect(editor);
        BlockingQueue<JsonNode> events = subscribe(session, boardId);

        // The owner works on the board while the editor watches.
        String cardId = createCard(owner, columnId, "Ship it");

        JsonNode created = nextEvent(events);
        assertThat(created.get("type").asText()).isEqualTo("CARD_CREATED");
        assertThat(created.get("boardId").asText()).isEqualTo(boardId);
        // actorId is what lets a client recognize (and skip) the echo of its own change.
        assertThat(created.get("actorId").asText()).isEqualTo(owner.id());
        assertThat(created.get("payload").get("title").asText()).isEqualTo("Ship it");
        assertThat(created.get("payload").get("columnId").asText()).isEqualTo(columnId);

        mvc.perform(auth(patch("/api/cards/" + cardId), owner)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":{\"from\":\"Ship it\",\"to\":\"Ship it twice\"}}"))
                .andExpect(status().isOk());
        JsonNode updated = nextEvent(events);
        assertThat(updated.get("type").asText()).isEqualTo("CARD_UPDATED");
        assertThat(updated.get("payload").get("title").asText()).isEqualTo("Ship it twice");

        mvc.perform(auth(patch("/api/cards/" + cardId + "/move"), owner)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetColumnId\":\"" + columnId + "\"}"))
                .andExpect(status().isOk());
        JsonNode moved = nextEvent(events);
        assertThat(moved.get("type").asText()).isEqualTo("CARD_MOVED");
        // The server's resolved rank rides along — it's what the client reconciles to.
        assertThat(moved.get("payload").get("rank").asText()).isNotBlank();

        mvc.perform(auth(delete("/api/cards/" + cardId), owner)).andExpect(status().isNoContent());
        JsonNode deleted = nextEvent(events);
        assertThat(deleted.get("type").asText()).isEqualTo("CARD_DELETED");
        assertThat(deleted.get("payload").get("id").asText()).isEqualTo(cardId);

        session.disconnect();
    }

    @Test
    void memberReceivesColumnAndBoardEvents() throws Exception {
        TestUser owner = newUser();
        TestUser viewer = newUser();
        String boardId = createBoard(owner, "Live");
        invite(owner, boardId, viewer, "VIEWER");

        // A viewer can't write, but absolutely must see others' writes — read-only is not
        // the same as offline.
        StompSession session = connect(viewer);
        BlockingQueue<JsonNode> events = subscribe(session, boardId);

        String columnId = createColumn(owner, boardId, "To Do");
        JsonNode columnCreated = nextEvent(events);
        assertThat(columnCreated.get("type").asText()).isEqualTo("COLUMN_CREATED");
        assertThat(columnCreated.get("payload").get("title").asText()).isEqualTo("To Do");

        mvc.perform(auth(delete("/api/columns/" + columnId), owner)).andExpect(status().isNoContent());
        JsonNode columnDeleted = nextEvent(events);
        assertThat(columnDeleted.get("type").asText()).isEqualTo("COLUMN_DELETED");
        assertThat(columnDeleted.get("payload").get("id").asText()).isEqualTo(columnId);

        mvc.perform(auth(patch("/api/boards/" + boardId), owner)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Renamed live\"}"))
                .andExpect(status().isOk());
        JsonNode boardUpdated = nextEvent(events);
        assertThat(boardUpdated.get("type").asText()).isEqualTo("BOARD_UPDATED");
        assertThat(boardUpdated.get("payload").get("name").asText()).isEqualTo("Renamed live");
        // The broadcast board payload carries no myRole — a role belongs to one member, and
        // this message goes to all of them.
        assertThat(boardUpdated.get("payload").has("myRole")).isFalse();

        mvc.perform(auth(delete("/api/boards/" + boardId), owner)).andExpect(status().isNoContent());
        JsonNode boardDeleted = nextEvent(events);
        assertThat(boardDeleted.get("type").asText()).isEqualTo("BOARD_DELETED");
        assertThat(boardDeleted.get("payload").get("id").asText()).isEqualTo(boardId);

        session.disconnect();
    }

    @Test
    void removedMemberIsToldAndThenCutOff() throws Exception {
        TestUser owner = newUser();
        TestUser editor = newUser();
        String boardId = createBoard(owner, "Live");
        invite(owner, boardId, editor, "EDITOR");

        StompSession session = connect(editor);
        BlockingQueue<JsonNode> events = subscribe(session, boardId);

        String membershipId = null;
        JsonNode members = json(mvc.perform(auth(
                        org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                                .get("/api/boards/" + boardId + "/members"), owner))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        for (JsonNode m : members) {
            if (m.get("role").asText().equals("EDITOR")) {
                membershipId = m.get("id").asText();
            }
        }
        assertThat(membershipId).isNotNull();

        mvc.perform(auth(delete("/api/memberships/" + membershipId), owner))
                .andExpect(status().isNoContent());

        JsonNode removed = nextEvent(events);
        assertThat(removed.get("type").asText()).isEqualTo("MEMBER_REMOVED");
        // The userId is the point: it's how the editor recognizes that they are the one who
        // just lost access, rather than some other member.
        assertThat(removed.get("payload").get("userId").asText()).isEqualTo(editor.id());

        // Then nothing later reaches them, even though this client keeps its socket open.
        createColumn(owner, boardId, "After removal");
        assertSilent(events);
        session.disconnect();
    }

    @Test
    void eventsGoOnlyToTheirOwnBoardsTopic() throws Exception {
        TestUser owner = newUser();
        String watched = createBoard(owner, "Watched");
        String other = createBoard(owner, "Other");
        String otherColumn = createColumn(owner, other, "Elsewhere");

        StompSession session = connect(owner);
        BlockingQueue<JsonNode> events = subscribe(session, watched);

        // Busy work on a board this subscriber isn't watching — even though it's the *same
        // user*, subscribed to a different topic.
        createCard(owner, otherColumn, "Not yours");
        assertSilent(events);

        session.disconnect();
    }

    // ---------------------------------------------------------------- presence (M6)

    @Test
    void viewersSeeEachOtherComeAndGo() throws Exception {
        TestUser owner = newUser();
        TestUser editor = newUser();
        String boardId = createBoard(owner, "Live");
        invite(owner, boardId, editor, "EDITOR");

        // The owner opens the board first: presence lists them alone.
        StompSession ownerSession = connect(owner);
        BlockingQueue<JsonNode> ownerEvents = subscribe(ownerSession, boardId);
        assertThat(viewerIds(nextPresence(ownerEvents))).containsExactly(owner.id());

        // The editor opens it too: both sockets learn the two-viewer set.
        StompSession editorSession = connect(editor);
        BlockingQueue<JsonNode> editorEvents = subscribe(editorSession, boardId);
        assertThat(viewerIds(nextPresence(ownerEvents)))
                .containsExactlyInAnyOrder(owner.id(), editor.id());
        assertThat(viewerIds(nextPresence(editorEvents)))
                .containsExactlyInAnyOrder(owner.id(), editor.id());

        // The editor closes the board: the owner sees them drop out.
        editorSession.disconnect();
        assertThat(viewerIds(nextPresence(ownerEvents))).containsExactly(owner.id());

        ownerSession.disconnect();
    }

    /**
     * A browser that vanishes without closing its socket (laptop lid shut, network gone) never
     * says goodbye, so only heartbeats can tell. This client asks for them on CONNECT, as the
     * frontend does, then sends nothing more. The server must drop it after three missed beats.
     */
    @Test
    void aViewerWhoseConnectionGoesSilentDropsOutOfPresence() throws Exception {
        TestUser owner = newUser();
        TestUser editor = newUser();
        String boardId = createBoard(owner, "Live");
        invite(owner, boardId, editor, "EDITOR");

        StompSession ownerSession = connect(owner);
        BlockingQueue<JsonNode> ownerEvents = subscribe(ownerSession, boardId);
        assertThat(viewerIds(nextPresence(ownerEvents))).containsExactly(owner.id());

        WebSocketSession silent = new StandardWebSocketClient()
                .execute(new TextWebSocketHandler(), "ws://localhost:" + port + "/ws")
                .get(5, TimeUnit.SECONDS);
        silent.sendMessage(new TextMessage("CONNECT\naccept-version:1.2\nheart-beat:10000,10000\n"
                + "Authorization:Bearer " + editor.token() + "\n\n\0"));
        silent.sendMessage(new TextMessage("SUBSCRIBE\nid:0\ndestination:/topic/board/" + boardId + "\n\n\0"));
        assertThat(viewerIds(nextPresence(ownerEvents)))
                .containsExactlyInAnyOrder(owner.id(), editor.id());

        // Three missed 10 s beats, checked on a 10 s tick: gone between 30 and 40 s.
        assertThat(viewerIds(nextPresence(ownerEvents, 45_000))).containsExactly(owner.id());

        ownerSession.disconnect();
    }

    // --- Re-spacing: when the end of a column runs out of rank room, the server rewrites every
    // sibling's rank. Viewers must get the new ranks, or they sort later cards against stale ones.

    /** Appends one empty column (or board) holds before its ranks run out. */
    private static final int APPENDS_BEFORE_EXHAUSTION = 288;

    @Test
    void appendThatRespacesAColumnBroadcastsItsFinalOrder() throws Exception {
        TestUser owner = newUser();
        String boardId = createBoard(owner, "Full");
        String columnId = createColumn(owner, boardId, "To Do");
        List<String> order = new ArrayList<>();
        for (int i = 0; i < APPENDS_BEFORE_EXHAUSTION; i++) {
            order.add(createCard(owner, columnId, "c" + i));
        }
        StompSession session = connect(owner);
        BlockingQueue<JsonNode> events = subscribe(session, boardId);

        order.add(createCard(owner, columnId, "one more"));

        JsonNode respaced = nextEvent(events);
        assertThat(respaced.get("type").asText()).isEqualTo("CARDS_RESPACED");
        // No actor: the person who added the card must apply it too, so nobody skips it as an echo.
        assertThat(respaced.get("actorId").isNull()).isTrue();
        assertThat(respaced.get("payload").get("columnId").asText()).isEqualTo(columnId);
        assertRanksInOrder(respaced.get("payload").get("ranks"), order);
        JsonNode created = nextEvent(events);
        assertThat(created.get("type").asText()).isEqualTo("CARD_CREATED");
        assertThat(created.get("payload").get("rank").asText()).isEqualTo(lastRank(respaced));

        session.disconnect();
    }

    @Test
    void moveThatRespacesAColumnBroadcastsItsFinalOrder() throws Exception {
        TestUser owner = newUser();
        String boardId = createBoard(owner, "Full");
        String columnId = createColumn(owner, boardId, "To Do");
        List<String> order = new ArrayList<>();
        for (int i = 0; i < APPENDS_BEFORE_EXHAUSTION; i++) {
            order.add(createCard(owner, columnId, "c" + i));
        }
        StompSession session = connect(owner);
        BlockingQueue<JsonNode> events = subscribe(session, boardId);

        // Move the first card to the end: the end is exhausted, so the move re-spaces the column.
        String first = order.remove(0);
        order.add(first);
        mvc.perform(auth(patch("/api/cards/" + first + "/move"), owner)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetColumnId\":\"" + columnId + "\"}"))
                .andExpect(status().isOk());

        JsonNode respaced = nextEvent(events);
        assertThat(respaced.get("type").asText()).isEqualTo("CARDS_RESPACED");
        assertRanksInOrder(respaced.get("payload").get("ranks"), order);
        JsonNode moved = nextEvent(events);
        assertThat(moved.get("type").asText()).isEqualTo("CARD_MOVED");
        assertThat(moved.get("payload").get("rank").asText()).isEqualTo(lastRank(respaced));

        session.disconnect();
    }

    @Test
    void columnAppendThatRespacesTheBoardBroadcastsItsFinalOrder() throws Exception {
        TestUser owner = newUser();
        String boardId = createBoard(owner, "Wide");
        List<String> order = new ArrayList<>();
        for (int i = 0; i < APPENDS_BEFORE_EXHAUSTION; i++) {
            order.add(createColumn(owner, boardId, "col" + i));
        }
        StompSession session = connect(owner);
        BlockingQueue<JsonNode> events = subscribe(session, boardId);

        order.add(createColumn(owner, boardId, "one more"));

        JsonNode respaced = nextEvent(events);
        assertThat(respaced.get("type").asText()).isEqualTo("COLUMNS_RESPACED");
        assertThat(respaced.get("actorId").isNull()).isTrue();
        assertRanksInOrder(respaced.get("payload").get("ranks"), order);
        JsonNode created = nextEvent(events);
        assertThat(created.get("type").asText()).isEqualTo("COLUMN_CREATED");
        assertThat(created.get("payload").get("rank").asText()).isEqualTo(lastRank(respaced));

        session.disconnect();
    }

    /** The payload lists every item in {@code expectedIds} order, with strictly increasing ranks. */
    private void assertRanksInOrder(JsonNode ranks, List<String> expectedIds) {
        List<String> ids = new ArrayList<>();
        String previous = "";
        for (JsonNode entry : ranks) {
            ids.add(entry.get("id").asText());
            assertThat(entry.get("rank").asText()).isGreaterThan(previous);
            previous = entry.get("rank").asText();
        }
        assertThat(ids).containsExactlyElementsOf(expectedIds);
    }

    private String lastRank(JsonNode respaced) {
        JsonNode ranks = respaced.get("payload").get("ranks");
        return ranks.get(ranks.size() - 1).get("rank").asText();
    }

    // ---------------------------------------------------------------- sequence numbers

    /**
     * Every board event carries the board's next sequence number, so a client can tell when it
     * missed one. Fifty creates released together must still be numbered without a gap or a
     * repeat, and the board snapshot must report the last number.
     */
    @Test
    void parallelWritesAreNumberedWithoutGapsAndTheSnapshotCarriesTheLast() throws Exception {
        TestUser owner = newUser();
        String boardId = createBoard(owner, "Seq");
        String columnId = createColumn(owner, boardId, "Todo");
        StompSession session = connect(owner);
        BlockingQueue<JsonNode> events = subscribe(session, boardId);

        race(50, i -> auth(post("/api/columns/" + columnId + "/cards"), owner)
                .header("X-Client-Id", "tab-" + i)
                .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"c" + i + "\"}"));

        List<Long> seqs = new ArrayList<>();
        Map<Long, JsonNode> live = new HashMap<>();
        for (int i = 0; i < 50; i++) {
            JsonNode event = nextEvent(events);
            seqs.add(event.get("seq").asLong());
            live.put(event.get("seq").asLong(), event);
        }
        long first = Collections.min(seqs);
        assertThat(seqs).containsExactlyInAnyOrderElementsOf(
                LongStream.range(first, first + 50).boxed().toList());

        JsonNode snapshot = json(mvc.perform(auth(get("/api/boards/" + boardId), owner))
                .andReturn().getResponse().getContentAsString());
        assertThat(snapshot.get("seq").asLong()).isEqualTo(first + 49);

        // Each event names the tab that made it, so only that tab skips it as its own echo.
        assertThat(live.values()).allSatisfy(e -> assertThat(e.get("clientId").asText())
                .isEqualTo("tab-" + e.get("payload").get("title").asText().substring(1)));

        // A client that missed them all gets the same 50 events back from the log, field for field
        // (only the timestamp differs: live events are stamped when sent, stored ones when saved).
        JsonNode replay = json(mvc.perform(auth(get("/api/boards/" + boardId + "/events")
                        .param("after", String.valueOf(first - 1)), owner))
                .andReturn().getResponse().getContentAsString());
        assertThat(replay).hasSize(50);
        for (JsonNode stored : replay) {
            JsonNode sent = live.get(stored.get("seq").asLong());
            for (String field : List.of("type", "boardId", "seq", "actorId", "clientId", "payload")) {
                assertThat(stored.get(field)).as(field).isEqualTo(sent.get(field));
            }
        }

        session.disconnect();
    }

    /** A write that rolls back must not use up a number: the next event follows on directly. */
    @Test
    void aRolledBackWriteLeavesNoGap() throws Exception {
        TestUser owner = newUser();
        TestUser joiner = newUser();
        String boardId = createBoard(owner, "Seq");
        String token = json(mvc.perform(auth(post("/api/boards/" + boardId + "/invite-link"), owner)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"role\":\"EDITOR\"}"))
                .andReturn().getResponse().getContentAsString()).get("token").asText();
        StompSession session = connect(owner);
        BlockingQueue<JsonNode> events = subscribe(session, boardId);

        // Three simultaneous accepts: one adds the member; the others lose on the unique key.
        race(3, i -> auth(post("/api/invite-links/" + token + "/accept"), joiner));
        createColumn(owner, boardId, "After");

        JsonNode added = nextEvent(events);
        JsonNode column = nextEvent(events);
        assertThat(added.get("type").asText()).isEqualTo("MEMBER_ADDED");
        assertThat(column.get("type").asText()).isEqualTo("COLUMN_CREATED");
        assertThat(column.get("seq").asLong()).isEqualTo(added.get("seq").asLong() + 1);

        session.disconnect();
    }

    private interface Request {
        MockHttpServletRequestBuilder build(int i) throws Exception;
    }

    /** Run {@code n} requests on {@code n} threads, released together, and return their responses. */
    private List<MockHttpServletResponse> race(int n, Request request) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<MockHttpServletResponse>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                MockHttpServletRequestBuilder builder = request.build(i);
                futures.add(pool.submit(() -> {
                    go.await();
                    return mvc.perform(builder).andReturn().getResponse();
                }));
            }
            go.countDown();
            List<MockHttpServletResponse> responses = new ArrayList<>();
            for (Future<MockHttpServletResponse> f : futures) {
                responses.add(f.get(30, TimeUnit.SECONDS));
            }
            return responses;
        } finally {
            pool.shutdownNow();
        }
    }

    // ---------------------------------------------------------------- refusal

    /**
     * A CONNECT the interceptor refuses must not yield a usable session.
     *
     * <p>The assertion is on the refusal, not on the server's wording, because the client can't
     * reliably observe the wording: the server answers with an ERROR frame and closes the
     * socket, and the close routinely wins the race, so the client sees
     * {@code ConnectionLostException} instead. That's fine — a caller who cannot obtain a
     * session cannot hear a board either way, and the exact reason is deliberately vague on the
     * wire anyway.
     */
    private void assertConnectRefused(String authorizationHeader) {
        assertThatThrownBy(() -> connectWithToken(authorizationHeader))
                .as("a rejected CONNECT must not produce a session")
                .isNotNull();
    }

    @Test
    void connectWithoutAnAccessTokenIsRejected() {
        assertConnectRefused(null);
    }

    @Test
    void connectWithAGarbageTokenIsRejected() {
        assertConnectRefused("Bearer not-a-jwt");
    }

    @Test
    void connectWithAnOldRefreshJwtIsRejected(@Value("${app.jwt.secret}") String secret) throws Exception {
        TestUser user = newUser();
        // Refresh tokens used to be JWTs signed with the same key. Ones issued before the switch
        // stay valid-looking for 7 days; they must not open a live feed.
        String old = io.jsonwebtoken.Jwts.builder().subject(user.id()).claim("type", "refresh")
                .expiration(new java.util.Date(System.currentTimeMillis() + 60_000))
                .signWith(io.jsonwebtoken.security.Keys.hmacShaKeyFor(secret.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .compact();
        assertConnectRefused("Bearer " + old);
    }

    @Test
    void nonMemberCannotSubscribeToABoardTopic() throws Exception {
        TestUser owner = newUser();
        TestUser stranger = newUser();
        String boardId = createBoard(owner, "Private");
        String columnId = createColumn(owner, boardId, "To Do");

        // The stranger is a legitimately signed-in user — they just have no business here.
        StompSession session = connect(stranger);
        BlockingQueue<JsonNode> events = subscribe(session, boardId);

        // The refusal is terminal: the server answers the SUBSCRIBE with an ERROR frame and
        // closes the session, so there is no subscription left to leak through.
        assertThat(session.isConnected()).isFalse();

        createCard(owner, columnId, "Secret");
        assertSilent(events);
    }

    @Test
    void subscribingToAnUnknownDestinationIsRejected() throws Exception {
        TestUser user = newUser();
        StompSession session = connect(user);

        session.subscribe("/topic/everything", new StompFrameHandler() {
            @Override
            public Type getPayloadType(StompHeaders headers) {
                return JsonNode.class;
            }

            @Override
            public void handleFrame(StompHeaders headers, Object payload) {
                // no-op; the point is that we never get here
            }
        });
        Thread.sleep(400);

        assertThat(session.isConnected()).isFalse();
    }
}
