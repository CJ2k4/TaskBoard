package org.cj.server.board;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import org.cj.server.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Appending past the end of the rank space. Each append takes a rank after the current last
 * one, so a long column eventually runs out of room; adding or restoring must then re-space the
 * column and still succeed, keeping the order users see.
 */
class RankExhaustionIntegrationTest extends IntegrationTest {

    /** Appends one empty column holds before its ranks run out (measured on {@code LexoRank}). */
    private static final int APPENDS_BEFORE_EXHAUSTION = 288;

    @Test
    void addingCardsPastTheRankSpaceKeepsWorkingInOrder() throws Exception {
        String token = newUserToken();
        String boardId = createBoard(token);
        String columnId = createColumn(token, boardId, "Todo");

        List<String> titles = IntStream.range(0, 300).mapToObj(i -> "c" + i).toList();
        for (String title : titles) {
            createCard(token, columnId, title);
        }

        assertThat(cardTitles(token, boardId, 0)).containsExactlyElementsOf(titles);
    }

    @Test
    void restoringIntoAFullColumnPutsTheCardLast() throws Exception {
        String token = newUserToken();
        String boardId = createBoard(token);
        String columnId = createColumn(token, boardId, "Todo");
        String binned = createCard(token, columnId, "binned");
        mvc.perform(auth(delete("/api/cards/" + binned), token)).andExpect(status().isNoContent());

        List<String> titles = new ArrayList<>();
        for (int i = 0; i < APPENDS_BEFORE_EXHAUSTION; i++) {
            titles.add("c" + i);
            createCard(token, columnId, "c" + i);
        }
        mvc.perform(auth(post("/api/cards/" + binned + "/restore"), token)).andExpect(status().isOk());

        titles.add("binned");
        assertThat(cardTitles(token, boardId, 0)).containsExactlyElementsOf(titles);
    }

    @Test
    void addingColumnsPastTheRankSpaceKeepsWorkingInOrder() throws Exception {
        String token = newUserToken();
        String boardId = createBoard(token);

        List<String> titles = IntStream.range(0, 300).mapToObj(i -> "col" + i).toList();
        for (String title : titles) {
            createColumn(token, boardId, title);
        }

        List<String> shown = new ArrayList<>();
        board(token, boardId).get("columns").forEach(c -> shown.add(c.get("column").get("title").asText()));
        assertThat(shown).containsExactlyElementsOf(titles);
    }

    private List<String> cardTitles(String token, String boardId, int column) throws Exception {
        List<String> titles = new ArrayList<>();
        board(token, boardId).get("columns").get(column).get("cards").forEach(c -> titles.add(c.get("title").asText()));
        return titles;
    }

    private JsonNode board(String token, String boardId) throws Exception {
        return om.readTree(mvc.perform(auth(get("/api/boards/" + boardId), token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
    }

    private String createBoard(String token) throws Exception {
        return created(token, "/api/boards", "{\"name\":\"Board\"}");
    }

    private String createColumn(String token, String boardId, String title) throws Exception {
        return created(token, "/api/boards/" + boardId + "/columns", "{\"title\":\"" + title + "\"}");
    }

    private String createCard(String token, String columnId, String title) throws Exception {
        return created(token, "/api/columns/" + columnId + "/cards", "{\"title\":\"" + title + "\"}");
    }

    private String created(String token, String path, String body) throws Exception {
        return om.readTree(mvc.perform(auth(post(path), token)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).get("id").asText();
    }
}
