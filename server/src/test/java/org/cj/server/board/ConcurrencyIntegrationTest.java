package org.cj.server.board;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.cj.server.board.entity.Card;
import org.cj.server.board.repository.CardRepository;
import org.cj.server.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Concurrent writes to one board, released together, asserting only what a user can observe
 * afterwards: card order, whether a card that got a 201 still exists, whether a binned card
 * stays binned. Each race is retried over several rounds because a single run can miss the
 * window; one bad round is a failure.
 */
class ConcurrencyIntegrationTest extends IntegrationTest {

    private static final int ROUNDS = 20;

    @Autowired
    CardRepository cardRepository;

    @Test
    void parallelCreatesIntoOneColumnGetDistinctRanks() throws Exception {
        String token = newUserToken();
        String columnId = createColumn(token, createBoard(token), "Todo");

        List<MockHttpServletResponse> results = race(50, i ->
                json(post("/api/columns/" + columnId + "/cards"), token, "{\"title\":\"c" + i + "\"}"));

        assertThat(results).allSatisfy(r -> assertThat(r.getStatus()).isEqualTo(201));
        List<String> ranks = cardRepository.findByColumnIdAndDeletedAtIsNullOrderByRankAsc(UUID.fromString(columnId))
                .stream().map(Card::getRank).toList();
        assertThat(ranks).hasSize(50);
        assertThat(new HashSet<>(ranks)).hasSize(50);
    }

    @Test
    void deletingAColumnNeverDestroysACardCreatedIntoIt() throws Exception {
        String token = newUserToken();
        String boardId = createBoard(token);

        for (int round = 0; round < ROUNDS; round++) {
            String columnId = createColumn(token, boardId, "Doomed " + round);
            List<MockHttpServletResponse> results = race(2, i -> i == 0
                    ? json(post("/api/columns/" + columnId + "/cards"), token, "{\"title\":\"late\"}")
                    : auth(delete("/api/columns/" + columnId), token));
            MockHttpServletResponse create = results.get(0);
            MockHttpServletResponse del = results.get(1);

            assertThat(create.getStatus()).as("create, round %d", round).isIn(201, 404);
            assertThat(del.getStatus()).as("delete, round %d", round).isIn(204, 409);
            if (create.getStatus() == 201) {
                UUID cardId = UUID.fromString(om.readTree(create.getContentAsString()).get("id").asText());
                assertThat(cardRepository.existsById(cardId))
                        .as("card that got a 201 still exists, round %d", round).isTrue();
            }
        }
    }

    @Test
    void aMoveRacingABinNeverBringsTheCardBack() throws Exception {
        String token = newUserToken();
        String boardId = createBoard(token);
        String from = createColumn(token, boardId, "From");
        String to = createColumn(token, boardId, "To");

        for (int round = 0; round < ROUNDS; round++) {
            String cardId = createCard(token, from, "card " + round);
            List<MockHttpServletResponse> results = race(2, i -> i == 0
                    ? json(patch("/api/cards/" + cardId + "/move"), token, "{\"targetColumnId\":\"" + to + "\"}")
                    : auth(delete("/api/cards/" + cardId), token));

            assertThat(results.get(1).getStatus()).as("bin, round %d", round).isEqualTo(204);
            assertThat(cardRepository.findById(UUID.fromString(cardId)).orElseThrow().isBinned())
                    .as("binned card stays binned, round %d", round).isTrue();
        }
    }

    @Test
    void twoMovesFromTheSameOriginGiveOneMoveAndOneConflict() throws Exception {
        String token = newUserToken();
        String boardId = createBoard(token);
        String from = createColumn(token, boardId, "From");
        String left = createColumn(token, boardId, "Left");
        String right = createColumn(token, boardId, "Right");

        for (int round = 0; round < ROUNDS; round++) {
            String cardId = createCard(token, from, "card " + round);
            List<MockHttpServletResponse> results = race(2, i -> json(patch("/api/cards/" + cardId + "/move"), token,
                    "{\"targetColumnId\":\"" + (i == 0 ? left : right) + "\",\"fromColumnId\":\"" + from + "\"}"));

            List<Integer> statuses = results.stream().map(MockHttpServletResponse::getStatus).sorted().toList();
            assertThat(statuses).as("round %d", round).containsExactly(200, 409);
            String winner = results.get(0).getStatus() == 200 ? left : right;
            assertThat(cardRepository.findById(UUID.fromString(cardId)).orElseThrow().getColumnId().toString())
                    .as("the card is where the winner put it, round %d", round).isEqualTo(winner);
            MockHttpServletResponse loser = results.get(0).getStatus() == 409 ? results.get(0) : results.get(1);
            assertThat(om.readTree(loser.getContentAsString()).at("/current/card/columnId").asText())
                    .as("the 409 says where the card is now, round %d", round).isEqualTo(winner);
        }
    }

    @Test
    void anEditRacingAMoveKeepsBoth() throws Exception {
        String token = newUserToken();
        String boardId = createBoard(token);
        String from = createColumn(token, boardId, "From");
        String to = createColumn(token, boardId, "To");

        for (int round = 0; round < ROUNDS; round++) {
            String before = "before " + round;
            String cardId = createCard(token, from, before);
            String title = "after " + round;
            List<MockHttpServletResponse> results = race(2, i -> i == 0
                    ? json(patch("/api/cards/" + cardId + "/move"), token, "{\"targetColumnId\":\"" + to + "\"}")
                    : json(patch("/api/cards/" + cardId), token,
                            "{\"title\":{\"from\":\"" + before + "\",\"to\":\"" + title + "\"}}"));

            assertThat(results).allSatisfy(r -> assertThat(r.getStatus()).isEqualTo(200));
            Card card = cardRepository.findById(UUID.fromString(cardId)).orElseThrow();
            assertThat(card.getColumnId().toString()).as("move kept, round %d", round).isEqualTo(to);
            assertThat(card.getTitle()).as("edit kept, round %d", round).isEqualTo(title);
        }
    }

    @Test
    void aDoubleClickedInviteLinkNeverAnswers500() throws Exception {
        String owner = newUserToken();
        String boardId = createBoard(owner);
        MockHttpServletResponse link = mvc.perform(
                json(post("/api/boards/" + boardId + "/invite-link"), owner, "{\"role\":\"EDITOR\"}"))
                .andReturn().getResponse();
        String token = om.readTree(link.getContentAsString()).get("token").asText();

        for (int round = 0; round < ROUNDS; round++) {
            String joiner = newUserToken();
            List<MockHttpServletResponse> results = race(3, i -> auth(post("/api/invite-links/" + token + "/accept"), joiner));

            List<Integer> statuses = results.stream().map(MockHttpServletResponse::getStatus).toList();
            assertThat(statuses).as("round %d", round).allMatch(s -> s == 200 || s == 409).contains(200);
        }
    }

    // --- harness ---

    private interface Request {
        MockHttpServletRequestBuilder build(int i) throws Exception;
    }

    /** Run {@code n} requests on {@code n} threads, released together, and return their responses in order. */
    private List<MockHttpServletResponse> race(int n, Request request) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        try {
            CountDownLatch ready = new CountDownLatch(n);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<MockHttpServletResponse>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                MockHttpServletRequestBuilder builder = request.build(i);
                Callable<MockHttpServletResponse> call = () -> {
                    ready.countDown();
                    go.await();
                    return mvc.perform(builder).andReturn().getResponse();
                };
                futures.add(pool.submit(call));
            }
            ready.await();
            go.countDown();
            List<MockHttpServletResponse> responses = new ArrayList<>();
            for (Future<MockHttpServletResponse> f : futures) {
                responses.add(f.get());
            }
            return responses;
        } finally {
            pool.shutdownNow();
        }
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder b, String token, String body) {
        return auth(b, token).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private String createBoard(String token) throws Exception {
        return idOf(json(post("/api/boards"), token, "{\"name\":\"Race board\"}"));
    }

    private String createColumn(String token, String boardId, String title) throws Exception {
        return idOf(json(post("/api/boards/" + boardId + "/columns"), token, "{\"title\":\"" + title + "\"}"));
    }

    private String createCard(String token, String columnId, String title) throws Exception {
        return idOf(json(post("/api/columns/" + columnId + "/cards"), token, "{\"title\":\"" + title + "\"}"));
    }

    private String idOf(MockHttpServletRequestBuilder request) throws Exception {
        return om.readTree(mvc.perform(request).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).get("id").asText();
    }
}
