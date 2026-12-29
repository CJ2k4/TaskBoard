package org.cj.server.board;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.ResultMatcher;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import org.cj.server.board.service.BinPurgeJob;
import org.cj.server.support.IntegrationTest;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * {@code GET /api/boards/{id}/events?after=n}: a client that missed events fetches exactly the
 * ones numbered above {@code n}, or gets 410 and reloads the board when they are not all kept.
 */
class EventReplayIntegrationTest extends IntegrationTest {

    @Autowired
    JdbcClient jdbc;

    @Autowired
    BinPurgeJob purgeJob;

    private JsonNode send(MockHttpServletRequestBuilder b, String token, String body) throws Exception {
        if (body != null) {
            b.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        String json = mvc.perform(auth(b, token)).andReturn().getResponse().getContentAsString();
        return json.isEmpty() ? null : om.readTree(json);
    }

    private JsonNode events(String token, String boardId, long after, ResultMatcher expected) throws Exception {
        String json = mvc.perform(auth(get("/api/boards/" + boardId + "/events").param("after", "" + after), token))
                .andExpect(expected)
                .andReturn().getResponse().getContentAsString();
        return om.readTree(json);
    }

    private long snapshotSeq(String token, String boardId) throws Exception {
        return send(get("/api/boards/" + boardId), token, null).get("seq").asLong();
    }

    /** A board whose log holds exactly two events: seq 1 COLUMN_CREATED, seq 2 CARD_CREATED. */
    private String newBoardWithColumn(String token) throws Exception {
        String boardId = send(post("/api/boards"), token, "{\"name\":\"Replay\"}").get("id").asText();
        String columnId = send(post("/api/boards/" + boardId + "/columns"), token, "{\"title\":\"Todo\"}")
                .get("id").asText();
        send(post("/api/columns/" + columnId + "/cards"), token, "{\"title\":\"Seed\"}");
        return boardId;
    }

    private String columnId(String token, String boardId) throws Exception {
        return send(get("/api/boards/" + boardId), token, null).get("columns").get(0).get("column").get("id").asText();
    }

    @Test
    void replayReturnsExactlyTheEventsAfterTheSnapshot() throws Exception {
        String owner = newUserToken();
        String boardId = newBoardWithColumn(owner);
        String columnId = columnId(owner, boardId);
        long seen = snapshotSeq(owner, boardId);

        String cardId = send(post("/api/columns/" + columnId + "/cards"), owner, "{\"title\":\"First\"}")
                .get("id").asText();
        send(post("/api/columns/" + columnId + "/cards"), owner, "{\"title\":\"Second\"}");
        send(patch("/api/cards/" + cardId), owner, "{\"title\":{\"from\":\"First\",\"to\":\"First, renamed\"}}");

        JsonNode missed = events(owner, boardId, seen, status().isOk());
        List<String> got = new ArrayList<>();
        missed.forEach(e -> got.add(e.get("seq").asLong() - seen + " " + e.get("type").asText()
                + " " + e.get("payload").get("title").asText()));
        assertThat(got).containsExactly(
                "1 CARD_CREATED First",
                "2 CARD_CREATED Second",
                "3 CARD_UPDATED First, renamed");
        assertThat(missed.get(0).get("boardId").asText()).isEqualTo(boardId);

        assertThat(events(owner, boardId, seen + 3, status().isOk())).isEmpty();
        assertThat(snapshotSeq(owner, boardId)).isEqualTo(seen + 3);
    }

    @Test
    void aRangeTheLogNoLongerHoldsIsGone() throws Exception {
        String owner = newUserToken();
        String boardId = newBoardWithColumn(owner);
        long last = snapshotSeq(owner, boardId);
        assertThat(last).isEqualTo(2);

        jdbc.sql("DELETE FROM board_event WHERE board_id = ? AND seq = 1").param(UUID.fromString(boardId)).update();

        events(owner, boardId, 0, status().isGone());
        assertThat(events(owner, boardId, 1, status().isOk())).hasSize(1);
        events(owner, boardId, last + 1, status().isGone());
        events(owner, boardId, -1, status().isBadRequest());
    }

    @Test
    void onlyMembersCanReadTheEvents() throws Exception {
        String owner = newUserToken();
        String stranger = newUserToken();
        String boardId = newBoardWithColumn(owner);

        events(stranger, boardId, 0, status().isNotFound());
    }

    @Test
    void thePurgeJobDropsEventsOlderThanAWeek() throws Exception {
        String owner = newUserToken();
        String boardId = newBoardWithColumn(owner);
        UUID board = UUID.fromString(boardId);
        jdbc.sql("UPDATE board_event SET created_at = now() - interval '8 days' WHERE board_id = ? AND seq = 1")
                .param(board).update();

        purgeJob.purgeExpired();

        List<Long> kept = jdbc.sql("SELECT seq FROM board_event WHERE board_id = ? ORDER BY seq")
                .param(board).query(Long.class).list();
        assertThat(kept).containsExactly(2L);
    }
}
