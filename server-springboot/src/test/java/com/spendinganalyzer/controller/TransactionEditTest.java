package com.spendinganalyzer.controller;

import com.spendinganalyzer.dto.DateRange;
import com.spendinganalyzer.dto.ErrorResponse;
import com.spendinganalyzer.model.ParsedTransaction;
import com.spendinganalyzer.model.RefundPair;
import com.spendinganalyzer.model.Transaction;
import com.spendinganalyzer.model.TransferPair;
import com.spendinganalyzer.repository.MerchantCategoryRepository;
import com.spendinganalyzer.repository.RefundPairRepository;
import com.spendinganalyzer.repository.SplitRepaymentRepository;
import com.spendinganalyzer.repository.TransactionRepository;
import com.spendinganalyzer.repository.TransferPairRepository;
import com.spendinganalyzer.service.ChangeLogService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class TransactionEditTest {

    @Autowired
    private ChangeLogService changeLog;

    @Autowired
    private RefundPairRepository refundPairs;

    @Autowired
    private TransferPairRepository transferPairs;

    @Autowired
    private SplitRepaymentRepository repayments;
    @Autowired
    private TransactionController controller;

    @Autowired
    private TransactionRepository transactions;

    @Autowired
    private MerchantCategoryRepository merchants;

    private long transactionId;

    @BeforeEach
    void seed() {
        transactions.insertBatch(
                List.of(new ParsedTransaction("2026-06-10", "EDIT ME LTD 4321", 42.00, "debit", null)),
                "edit-test-batch", 1L);

        transactionId = transactions.find(null, null, null, DateRange.ALL, 200, 0).stream()
                .filter(t -> t.uploadBatchId().equals("edit-test-batch"))
                .findFirst().orElseThrow().id();
    }

    /** Jackson would give us a Map; build one the same shape a request body produces. */
    private static Map<String, Object> body(Object... keyValues) {
        Map<String, Object> map = new HashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put((String) keyValues[i], keyValues[i + 1]);
        }
        return map;
    }

    private Transaction reload() {
        return transactions.findById(transactionId).orElseThrow();
    }

    // --- editing ----------------------------------------------------------------

    @Test
    @DisplayName("edits the fields supplied and leaves the rest alone")
    void editsOnlyWhatIsSupplied() {
        ResponseEntity<?> response = controller.update(transactionId, body("amount", 99.95));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        Transaction updated = reload();
        assertThat(updated.amount()).isEqualTo(99.95);
        assertThat(updated.description()).isEqualTo("EDIT ME LTD 4321");  // untouched
        assertThat(updated.date()).isEqualTo("2026-06-10");               // untouched
    }

    @Test
    @DisplayName("can change several fields at once")
    void editsMultipleFields() {
        controller.update(transactionId, body(
                "date", "2026-06-11",
                "description", "CORRECTED NAME",
                "amount", 12.34,
                "type", "credit"));

        Transaction updated = reload();
        assertThat(updated.date()).isEqualTo("2026-06-11");
        assertThat(updated.description()).isEqualTo("CORRECTED NAME");
        assertThat(updated.amount()).isEqualTo(12.34);
        assertThat(updated.type()).isEqualTo("credit");
    }

    @Test
    @DisplayName("changing the category still teaches merchant memory")
    void categoryChangeTeachesMemory() {
        controller.update(transactionId, body("category", "Groceries"));

        assertThat(reload().categorySource()).isEqualTo("user");
        // Store number stripped, matching how memory keys merchants.
        // findByKey returns every band for the merchant; a correction writes one catch-all.
        assertThat(merchants.findByKey("EDIT ME LTD")).singleElement()
                .extracting("category").isEqualTo("Groceries");
    }

    @Test
    @DisplayName("renaming and recategorising together keys memory on the new name")
    void memoryUsesTheNewDescription() {
        controller.update(transactionId, body(
                "description", "PROPER MERCHANT NAME",
                "category", "Shopping"));

        assertThat(merchants.findByKey("PROPER MERCHANT NAME")).isNotEmpty();
        assertThat(merchants.findByKey("EDIT ME LTD")).isEmpty();
    }

    // --- splitting ----------------------------------------------------------------

    @Test
    @DisplayName("sets a split share and note")
    void setsASplit() {
        ResponseEntity<?> response = controller.update(transactionId,
                body("split_share", 14.00, "split_note", "Split 3 ways with Alex and Sam"));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        Transaction updated = reload();
        assertThat(updated.splitShare()).isEqualTo(14.00);
        assertThat(updated.splitNote()).isEqualTo("Split 3 ways with Alex and Sam");
        assertThat(updated.amount()).isEqualTo(42.00); // the full charge is untouched
    }

    @Test
    @DisplayName("a share can be set with no note yet")
    void splitShareWithoutANoteYet() {
        controller.update(transactionId, body("split_share", 14.00));

        Transaction updated = reload();
        assertThat(updated.splitShare()).isEqualTo(14.00);
        assertThat(updated.splitNote()).isNull();
    }

    @Test
    @DisplayName("updating the note alone leaves an existing share untouched")
    void updatingNoteAloneLeavesShareUntouched() {
        controller.update(transactionId, body("split_share", 14.00, "split_note", "First note"));

        controller.update(transactionId, body("split_note", "Corrected note"));

        Transaction updated = reload();
        assertThat(updated.splitShare()).isEqualTo(14.00);
        assertThat(updated.splitNote()).isEqualTo("Corrected note");
    }

    @Test
    @DisplayName("changing the share alone carries the existing note forward")
    void changingShareAloneKeepsTheExistingNote() {
        controller.update(transactionId, body("split_share", 14.00, "split_note", "Split with Sam"));

        controller.update(transactionId, body("split_share", 21.00));

        Transaction updated = reload();
        assertThat(updated.splitShare()).isEqualTo(21.00);
        assertThat(updated.splitNote()).isEqualTo("Split with Sam");
    }

    @Test
    @DisplayName("an explicit null share clears both the share and the note together")
    void nullShareClearsSplit() {
        controller.update(transactionId, body("split_share", 14.00, "split_note", "Split with Sam"));

        controller.update(transactionId, body("split_share", null));

        Transaction updated = reload();
        assertThat(updated.splitShare()).isNull();
        assertThat(updated.splitNote()).isNull();
    }

    @Test
    @DisplayName("a zero share is allowed -- the whole charge belongs to someone else")
    void zeroShareIsAllowed() {
        assertThat(controller.update(transactionId, body("split_share", 0.0)).getStatusCode().value())
                .isEqualTo(200);
        assertThat(reload().splitShare()).isEqualTo(0.0);
    }

    @Test
    @DisplayName("rejects a share outside the transaction's amount")
    void rejectsShareOutsideAmount() {
        assertThat(controller.update(transactionId, body("split_share", -1.0)).getStatusCode().value())
                .isEqualTo(400);
        assertThat(controller.update(transactionId, body("split_share", 100.0)).getStatusCode().value())
                .isEqualTo(400);
        assertThat(reload().splitShare()).isNull();
    }

    @Test
    @DisplayName("a share is validated against a same-request amount change, not the old amount")
    void shareValidatedAgainstNewAmount() {
        // 42 -> 20 in the same request; 14 is valid against the new amount, invalid against the old.
        ResponseEntity<?> response = controller.update(transactionId,
                body("amount", 20.00, "split_share", 14.00));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(reload().splitShare()).isEqualTo(14.00);
    }

    @Test
    @DisplayName("a note with no share, ever, is rejected")
    void rejectsNoteWithoutAShare() {
        assertThat(controller.update(transactionId, body("split_note", "Split with Sam")).getStatusCode().value())
                .isEqualTo(400);
        assertThat(reload().splitNote()).isNull();
    }

    // --- validation -------------------------------------------------------------

    @Test
    @DisplayName("rejects a non-positive amount")
    void rejectsNonPositiveAmount() {
        // Amounts are stored unsigned with direction in `type`; a negative here would
        // quietly corrupt every total that sums the column.
        assertThat(controller.update(transactionId, body("amount", -5.0)).getStatusCode().value())
                .isEqualTo(400);
        assertThat(controller.update(transactionId, body("amount", 0.0)).getStatusCode().value())
                .isEqualTo(400);
        assertThat(reload().amount()).isEqualTo(42.00);
    }

    @Test
    @DisplayName("rejects a malformed date")
    void rejectsMalformedDate() {
        assertThat(controller.update(transactionId, body("date", "10/06/2026")).getStatusCode().value())
                .isEqualTo(400);
        assertThat(reload().date()).isEqualTo("2026-06-10");
    }

    @Test
    @DisplayName("rejects an empty description and an unknown type")
    void rejectsEmptyDescriptionAndBadType() {
        assertThat(controller.update(transactionId, body("description", "   ")).getStatusCode().value())
                .isEqualTo(400);
        assertThat(controller.update(transactionId, body("type", "refund")).getStatusCode().value())
                .isEqualTo(400);
    }

    @Test
    @DisplayName("rejects an unknown category")
    void rejectsUnknownCategory() {
        assertThat(controller.update(transactionId, body("category", "Nonsense")).getStatusCode().value())
                .isEqualTo(400);
    }

    @Test
    @DisplayName("rejects a request that changes nothing")
    void rejectsEmptyUpdate() {
        assertThat(controller.update(transactionId, body()).getStatusCode().value()).isEqualTo(400);
    }

    @Test
    @DisplayName("editing a transaction that does not exist is a 404")
    void editingMissingTransactionIs404() {
        assertThat(controller.update(999_999L, body("amount", 1.0)).getStatusCode().value())
                .isEqualTo(404);
    }

    // --- deleting ---------------------------------------------------------------

    @Test
    @DisplayName("deletes a transaction")
    void deletesTransaction() {
        assertThat(controller.delete(transactionId).getStatusCode().value()).isEqualTo(200);
        assertThat(transactions.findById(transactionId)).isEmpty();
    }

    @Test
    @DisplayName("deleting a transaction that does not exist is a 404")
    void deletingMissingTransactionIs404() {
        assertThat(controller.delete(999_999L).getStatusCode().value()).isEqualTo(404);
    }

    // --- a refused edit changes nothing -----------------------------------------------

    @Test
    @DisplayName("an edit with one bad part changes nothing at all, and leaves nothing in History")
    void refusedEditChangesNothing() {
        assertThat(controller.update(transactionId, body("amount", 40.0, "split_share", 60.0)).getStatusCode().value()).isEqualTo(400);
        assertThat(controller.update(transactionId, body("category", "Groceries", "note", "x".repeat(501))).getStatusCode().value())
                .isEqualTo(400);
        assertThat(controller.update(transactionId, body("description", "RENAMED", "split_note", "with Sam")).getStatusCode().value())
                .isEqualTo(400);

        assertThat(reload().amount()).isEqualTo(42.00);
        assertThat(reload().category()).isNull();
        assertThat(reload().description()).isEqualTo("EDIT ME LTD 4321");
        assertThat(merchants.findByKey("EDIT ME LTD")).isEmpty();
        assertThat(changeLog.recent(10)).isEmpty();
    }

    @Test
    @DisplayName("an amount can't drop below your own share of a split")
    void amountCantDropBelowTheShare() {
        controller.update(transactionId, body("split_share", 30.0, "split_note", "Sam"));

        var refused = controller.update(transactionId, body("amount", 20.0));
        assertThat(refused.getStatusCode().value()).isEqualTo(400);
        assertThat(((ErrorResponse) refused.getBody()).error()).contains("30.00");
        assertThat(reload().amount()).isEqualTo(42.00);

        // A row left like that before this was checked can still have the rest of it edited.
        transactions.updateSplit(transactionId, 60.0, "Sam");
        assertThat(controller.update(transactionId, body("category", "Groceries")).getStatusCode().value()).isEqualTo(200);
        assertThat(controller.update(transactionId, body("description", "RENAMED", "note", "ok")).getStatusCode().value()).isEqualTo(200);
        transactions.updateSplit(transactionId, 30.0, "Sam");

        // Changing both at once is fine, as is clearing the split along with it.
        assertThat(controller.update(transactionId, body("amount", 20.0, "split_share", 10.0)).getStatusCode().value()).isEqualTo(200);
        assertThat(reload().splitNote()).isEqualTo("Sam");
        assertThat(controller.update(transactionId, body("amount", 5.0, "split_share", null)).getStatusCode().value()).isEqualTo(200);
        assertThat(reload().splitShare()).isNull();
    }

    @Test
    @DisplayName("a transaction linked to another one keeps its direction until that's undone")
    void linkedTransactionKeepsItsDirection() {
        transactions.insertBatch(List.of(new ParsedTransaction("2026-06-12", "OTHER SIDE", 42.00, "credit", null)), "edit-test-batch", 1L);
        long credit = transactions.find(null, null, null, DateRange.ALL, 1, 0).get(0).id();

        refundPairs.save(transactionId, credit, RefundPair.CONFIRMED);
        assertThat(errorFrom(transactionId, "type", "credit")).contains("Manage → Refunds");
        assertThat(errorFrom(credit, "type", "debit")).contains("Manage → Refunds");
        // Anything else about it can still be corrected, and so can a type that isn't a change.
        assertThat(controller.update(credit, body("type", "credit", "amount", 41.00)).getStatusCode().value()).isEqualTo(200);
        refundPairs.deleteAll();

        transferPairs.save(transactionId, credit, TransferPair.CONFIRMED, null, null, null, null);
        assertThat(errorFrom(transactionId, "type", "credit")).contains("Manage → Transfers");
        transferPairs.deleteAll();

        repayments.insert(transactionId, 10.00, "2026-06-12", credit);
        assertThat(errorFrom(transactionId, "type", "credit")).contains("Manage → Repayments");
        assertThat(errorFrom(credit, "type", "debit")).contains("Manage → Repayments");
        repayments.deleteAll();

        assertThat(controller.update(transactionId, body("type", "credit")).getStatusCode().value()).isEqualTo(200);
    }

    private String errorFrom(long id, Object... change) {
        ResponseEntity<?> response = controller.update(id, body(change));
        assertThat(response.getStatusCode().value()).isEqualTo(400);
        return ((ErrorResponse) response.getBody()).error();
    }
}
