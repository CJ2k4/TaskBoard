package org.cj.server.board;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.cj.server.auth.entity.User;
import org.cj.server.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * A card edit names, per field, the value the editor started from. Two people editing different
 * fields of one card both keep their change; two people editing the same field get one save and
 * one 409, and the 409 changes nothing.
 */
class CardFieldConflictIntegrationTest extends IntegrationTest {

    private record Person(User user, String token) {
        String id() {
            return user.getId().toString();
        }
    }

    private Person person() {
        User u = createUser();
        return new Person(u, tokenFor(u));
    }

    private JsonNode send(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder req,
                          Person who, String body, int expected) throws Exception {
        return om.readTree(mvc.perform(auth(req, who.token())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().is(expected))
                .andReturn().getResponse().getContentAsString());
    }

    private ResultActions edit(String cardId, Person who, String body) throws Exception {
        return mvc.perform(auth(patch("/api/cards/" + cardId), who.token())
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private record Shared(String boardId, String cardId) {}

    /** Alice owns a board with one card titled "Draft"; Bob is an editor on it. */
    private Shared sharedCard(Person alice, Person bob) throws Exception {
        String boardId = send(post("/api/boards"), alice, "{\"name\":\"Shared\"}", 201).get("id").asText();
        String columnId = send(post("/api/boards/" + boardId + "/columns"), alice, "{\"title\":\"To do\"}", 201)
                .get("id").asText();
        send(post("/api/boards/" + boardId + "/invites"), alice,
                "{\"email\":\"" + bob.user().getEmail() + "\",\"role\":\"EDITOR\"}", 201);
        return new Shared(boardId, send(post("/api/columns/" + columnId + "/cards"), alice,
                "{\"title\":\"Draft\"}", 201).get("id").asText());
    }

    private JsonNode card(Shared shared, Person who) throws Exception {
        for (JsonNode column : om.readTree(mvc.perform(auth(get("/api/boards/" + shared.boardId()), who.token()))
                .andReturn().getResponse().getContentAsString()).get("columns")) {
            for (JsonNode c : column.get("cards")) {
                if (c.get("id").asText().equals(shared.cardId())) {
                    return c;
                }
            }
        }
        throw new AssertionError("card not on its board");
    }

    @Test
    void editsToDifferentFieldsAreBothKept() throws Exception {
        Person alice = person();
        Person bob = person();
        Shared shared = sharedCard(alice, bob);
        String cardId = shared.cardId();

        // Both opened the card while it was "Draft" and unassigned.
        edit(cardId, alice, "{\"title\":{\"from\":\"Draft\",\"to\":\"Final\"}}").andExpect(status().isOk());
        edit(cardId, bob, "{\"assigneeId\":{\"from\":null,\"to\":\"" + bob.id() + "\"}}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("Final"))
                .andExpect(jsonPath("$.assigneeId").value(bob.id()))
                .andExpect(jsonPath("$.editedBy").value(bob.id()));
    }

    @Test
    void editsToTheSameFieldConflictAndTheLoserChangesNothing() throws Exception {
        Person alice = person();
        Person bob = person();
        Shared shared = sharedCard(alice, bob);
        String cardId = shared.cardId();

        edit(cardId, alice, "{\"title\":{\"from\":\"Draft\",\"to\":\"Alice's title\"}}").andExpect(status().isOk());
        edit(cardId, bob, "{\"title\":{\"from\":\"Draft\",\"to\":\"Bob's title\"},"
                        + "\"label\":{\"from\":null,\"to\":\"Bob's label\"}}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.current.title").value("Alice's title"))
                .andExpect(jsonPath("$.current.editedBy").value(alice.id()));

        JsonNode after = card(shared, alice);
        assertThat(after.get("title").asText()).isEqualTo("Alice's title");
        assertThat(after.get("label").isNull()).as("Bob's label was not applied either").isTrue();
    }

    @Test
    void aRepeatedSaveIsNotAConflict() throws Exception {
        Person alice = person();
        Person bob = person();
        Shared shared = sharedCard(alice, bob);
        String cardId = shared.cardId();
        String save = "{\"title\":{\"from\":\"Draft\",\"to\":\"Final\"}}";

        edit(cardId, alice, save).andExpect(status().isOk());
        edit(cardId, alice, save).andExpect(status().isOk()).andExpect(jsonPath("$.title").value("Final"));
    }

    @Test
    void badChangesAreRejected() throws Exception {
        Person alice = person();
        Person bob = person();
        Shared shared = sharedCard(alice, bob);
        String cardId = shared.cardId();

        edit(cardId, alice, "{\"rank\":{\"from\":null,\"to\":\"0|zzz\"}}").andExpect(status().isBadRequest());
        edit(cardId, alice, "{\"title\":{\"from\":\"Draft\",\"to\":\"  \"}}").andExpect(status().isBadRequest());
        edit(cardId, alice, "{\"label\":{\"from\":null,\"to\":\"" + "x".repeat(41) + "\"}}")
                .andExpect(status().isBadRequest());
        edit(cardId, alice, "{}").andExpect(status().isBadRequest());
        edit(cardId, alice, "{\"title\":\"no from\"}").andExpect(status().isBadRequest());
        edit(cardId, alice, "{\"assigneeId\":{\"from\":null,\"to\":\"" + person().id() + "\"}}")
                .andExpect(status().isBadRequest());
    }
}
