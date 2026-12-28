package com.spendinganalyzer.controller;

import com.spendinganalyzer.model.ParsedTransaction;
import com.spendinganalyzer.repository.FilterPresetRepository;
import com.spendinganalyzer.repository.TagRepository;
import com.spendinganalyzer.repository.TransactionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "app.auth.password=")
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class TagControllerTest {

    @Autowired
    private FilterPresetRepository presets;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private TagController controller;

    @Autowired
    private TagRepository tags;

    @Autowired
    private TransactionRepository transactions;

    private long transactionId;

    @BeforeEach
    void seed() {
        transactions.insertBatch(
                List.of(new ParsedTransaction("2026-06-01", "FLIGHT", 200.00, "debit", null)),
                "tag-controller-batch", 1L);
        transactionId = transactions
                .find(null, null, null, com.spendinganalyzer.dto.DateRange.ALL, 1, 0).get(0).id();
    }

    @Test
    @DisplayName("lists every tag with its usage count")
    void listsTagsWithCounts() {
        tags.addTag(transactionId, "business trip");

        var list = controller.list();

        assertThat(list).extracting("name").containsExactly("business trip");
        assertThat(list.get(0).count()).isEqualTo(1);
    }

    @Test
    @DisplayName("deletes a tag everywhere, and reports a missing one as 404")
    void deletesTagEverywhere() {
        tags.addTag(transactionId, "business trip");

        ResponseEntity<?> response = controller.delete("business trip");

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(tags.exists("business trip")).isFalse();
        assertThat(controller.delete("business trip").getStatusCode().value()).isEqualTo(404);
    }

    @Test
    @DisplayName("a deleted transaction no longer counts, though its tag is kept for an undo")
    void deletedTransactionsDontCount() {
        tags.addTag(transactionId, "business trip");
        transactions.deleteById(transactionId);

        assertThat(controller.list()).singleElement().satisfies(t -> {
            assertThat(t.name()).isEqualTo("business trip");
            assertThat(t.count()).isZero();
        });
        assertThat(((Map<?, ?>) controller.delete("business trip").getBody()).get("transactionsUntagged")).isEqualTo(0);
    }

    @Test
    @DisplayName("deleting a tag clears it from saved filters, rather than leaving one that finds nothing")
    void deletingTagClearsSavedFilters() {
        tags.addTag(transactionId, "business trip");
        long preset = presets.upsert("Trips", "Travel", "Business Trip", null, null, null, null).id();

        controller.delete("business trip");

        assertThat(presets.findById(preset)).get().satisfies(p -> {
            assertThat(p.tag()).isNull();
            assertThat(p.category()).isEqualTo("Travel");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"50/50", "100%", "a;b", "back\\slash", "..", "what?", "#1", "café & co"})
    @DisplayName("any name that can be put on can be taken off and deleted")
    void unusualNamesCanBeRemoved(String name) throws Exception {
        tags.addTag(transactionId, name);

        mockMvc.perform(delete("/api/transactions/{id}/tags", transactionId).queryParam("name", name).with(csrf()))
                .andExpect(status().isOk());
        assertThat(tags.namesFor(transactionId)).isEmpty();
        mockMvc.perform(delete("/api/tags").queryParam("name", name).with(csrf())).andExpect(status().isOk());
        assertThat(tags.exists(name)).isFalse();
    }
}
