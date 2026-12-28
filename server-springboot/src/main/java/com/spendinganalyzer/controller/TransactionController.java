package com.spendinganalyzer.controller;

import com.spendinganalyzer.dto.DateRange;
import com.spendinganalyzer.dto.ErrorResponse;
import com.spendinganalyzer.dto.TransactionWithTags;
import com.spendinganalyzer.dto.TransactionsListResponse;
import com.spendinganalyzer.model.MerchantCategory;
import com.spendinganalyzer.model.Transaction;
import com.spendinganalyzer.model.TransactionReceipt;
import com.spendinganalyzer.repository.CategoryRepository;
import com.spendinganalyzer.repository.DuplicateDismissalRepository;
import com.spendinganalyzer.repository.MerchantCategoryRepository;
import com.spendinganalyzer.repository.TagRepository;
import com.spendinganalyzer.repository.TransactionReceiptRepository;
import com.spendinganalyzer.repository.TransactionRepository;
import com.spendinganalyzer.repository.RefundPairRepository;
import com.spendinganalyzer.repository.SplitRepaymentRepository;
import com.spendinganalyzer.repository.TransferPairRepository;
import com.spendinganalyzer.service.ChangeLogService;
import com.spendinganalyzer.service.MerchantNormalizer;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api")
public class TransactionController {
    /** Plenty for a reminder to yourself; a guard on the request, not a product limit. */
    public static final int MAX_NOTE_LENGTH = 500;

    private static final List<String> TYPES = List.of("debit", "credit");
    private static final Set<String> RECEIPT_CONTENT_TYPES = Set.of(
            "image/jpeg", "image/png", "image/webp", "image/heic", "application/pdf");

    private final TransactionRepository repository;
    private final CategoryRepository categoryRepository;
    private final MerchantCategoryRepository merchantCategoryRepository;
    private final TagRepository tagRepository;
    private final TransactionReceiptRepository receiptRepository;
    private final TransferPairRepository transferPairRepository;
    private final RefundPairRepository refundPairRepository;
    private final SplitRepaymentRepository splitRepaymentRepository;
    private final DuplicateDismissalRepository duplicateDismissalRepository;
    private final ChangeLogService changeLog;

    public TransactionController(
            TransactionRepository repository,
            CategoryRepository categoryRepository,
            MerchantCategoryRepository merchantCategoryRepository,
            TagRepository tagRepository,
            TransactionReceiptRepository receiptRepository,
            TransferPairRepository transferPairRepository,
            RefundPairRepository refundPairRepository,
            SplitRepaymentRepository splitRepaymentRepository,
            DuplicateDismissalRepository duplicateDismissalRepository,
            ChangeLogService changeLog
    ) {
        this.repository = repository;
        this.categoryRepository = categoryRepository;
        this.merchantCategoryRepository = merchantCategoryRepository;
        this.tagRepository = tagRepository;
        this.receiptRepository = receiptRepository;
        this.transferPairRepository = transferPairRepository;
        this.refundPairRepository = refundPairRepository;
        this.splitRepaymentRepository = splitRepaymentRepository;
        this.duplicateDismissalRepository = duplicateDismissalRepository;
        this.changeLog = changeLog;
    }

    @GetMapping("/transactions")
    public TransactionsListResponse list(
            @RequestParam(required = false) String category,
            @RequestParam(required = false) String month,
            @RequestParam(required = false) Long accountId,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false) String tag,
            @RequestParam(required = false) String search,
            @RequestParam(defaultValue = "200") int limit,
            @RequestParam(defaultValue = "0") int offset
    ) {
        DateRange range = DateRange.of(from, to);
        var transactions = repository.find(category, month, accountId, range, tag, search, limit, offset);
        int total = repository.count(category, month, accountId, range, tag, search);
        return new TransactionsListResponse(attachTags(transactions), total);
    }

    private List<TransactionWithTags> attachTags(List<Transaction> transactions) {
        List<Long> ids = transactions.stream().map(Transaction::id).toList();
        Map<Long, List<String>> tagsById = tagRepository.namesByTransactionId(ids);
        Set<Long> withReceipts = receiptRepository.transactionIdsWithReceipts(ids);
        Map<Long, Double> refunded = refundPairRepository.refundedByPurchase(ids);
        Map<Long, String> refundFor = refundPairRepository.refundedPurchaseDescriptions(ids);
        Map<Long, Double> repaid = splitRepaymentRepository.repaidByTransaction(ids);
        Map<Long, String> repaymentFor = splitRepaymentRepository.repaidChargeDescriptions(ids);
        return transactions.stream()
                .map(t -> new TransactionWithTags(t, tagsById.getOrDefault(t.id(), List.of()), withReceipts.contains(t.id()),
                        refunded.get(t.id()), refundFor.get(t.id()), owedLeft(t, repaid.get(t.id())), repaymentFor.get(t.id())))
                .toList();
    }

    /** On a split charge, what's still to come back (zero once settled); null on anything else. */
    private static Double owedLeft(Transaction t, Double repaid) {
        if (!"debit".equals(t.type()) || t.splitShare() == null) return null;
        long owed = Math.round(t.amount() * 100) - Math.round(t.splitShare() * 100);
        if (owed <= 0) return null;
        return Math.max(0, owed - (repaid == null ? 0 : Math.round(repaid * 100))) / 100.0;
    }

    /**
     * Attaches a receipt image or PDF to a transaction, replacing any existing one -- one per
     * transaction, so a re-upload is just a correction, not a second attachment to manage.
     */
    @PostMapping("/transactions/{id}/receipt")
    public ResponseEntity<?> uploadReceipt(@PathVariable long id, @RequestParam("file") MultipartFile file) {
        if (repository.findById(id).isEmpty()) {
            return ResponseEntity.status(404).body(new ErrorResponse("Transaction not found."));
        }
        if (file.isEmpty()) {
            return ResponseEntity.badRequest().body(new ErrorResponse("No file uploaded. Attach a file under field name 'file'."));
        }
        String contentType = file.getContentType();
        if (contentType == null || !RECEIPT_CONTENT_TYPES.contains(contentType)) {
            return ResponseEntity.badRequest().body(new ErrorResponse(
                    "A receipt must be a JPEG, PNG, WEBP, HEIC image, or a PDF."));
        }

        String filename = file.getOriginalFilename() != null ? file.getOriginalFilename() : "receipt";
        try {
            receiptRepository.upsert(id, filename, contentType, file.getBytes());
        } catch (IOException e) {
            return ResponseEntity.badRequest().body(new ErrorResponse("Failed to read uploaded file."));
        }
        return ResponseEntity.ok(Map.of("ok", true));
    }

    /** Streams the receipt back with its original content type and filename, for viewing inline or downloading. */
    @GetMapping("/transactions/{id}/receipt")
    public ResponseEntity<?> getReceipt(@PathVariable long id) {
        TransactionReceipt receipt = receiptRepository.find(id).orElse(null);
        if (receipt == null) {
            return ResponseEntity.status(404).body(new ErrorResponse("This transaction has no receipt."));
        }

        ContentDisposition disposition = ContentDisposition.inline()
                .filename(receipt.filename(), StandardCharsets.UTF_8)
                .build();
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .contentType(MediaType.parseMediaType(receipt.contentType()))
                .body(receipt.data());
    }

    @DeleteMapping("/transactions/{id}/receipt")
    public ResponseEntity<?> deleteReceipt(@PathVariable long id) {
        if (!receiptRepository.delete(id)) {
            return ResponseEntity.status(404).body(new ErrorResponse("This transaction has no receipt."));
        }
        return ResponseEntity.ok(Map.of("ok", true));
    }

    /** Tags a transaction, creating the tag first if this is the first time it's been used. */
    @PostMapping("/transactions/{id}/tags")
    public ResponseEntity<?> addTag(@PathVariable long id, @RequestBody Map<String, String> body) {
        if (repository.findById(id).isEmpty()) {
            return ResponseEntity.status(404).body(new ErrorResponse("Transaction not found."));
        }
        String name = body.get("name") == null ? "" : body.get("name").trim();
        if (name.isEmpty()) {
            return ResponseEntity.badRequest().body(new ErrorResponse("name is required."));
        }

        tagRepository.addTag(id, name);
        return ResponseEntity.ok(Map.of("ok", true, "tags", tagRepository.namesFor(id)));
    }

    /**
     * Untags a transaction; the tag itself remains for whatever other transactions carry it. The name
     * is a parameter, not part of the path: servers refuse a path holding an encoded "/", "%" or "\",
     * so a tag like "50/50" could be put on but never taken off.
     */
    @DeleteMapping("/transactions/{id}/tags")
    public ResponseEntity<?> removeTag(@PathVariable long id, @RequestParam String name) {
        if (repository.findById(id).isEmpty()) {
            return ResponseEntity.status(404).body(new ErrorResponse("Transaction not found."));
        }

        tagRepository.removeTag(id, name);
        return ResponseEntity.ok(Map.of("ok", true, "tags", tagRepository.namesFor(id)));
    }

    /**
     * Edits a transaction. Every field is optional, so a caller can change just the amount
     * or just the category.
     *
     * <p>Changing the category also teaches merchant memory — that correction is what makes
     * the fix durable, otherwise the same merchant is re-guessed on the next import.
     *
     * <p>{@code split_share}/{@code split_note} work like a category rename in one respect and
     * differently in another: like every other field here, omitting them entirely leaves an
     * existing split untouched. But {@code split_share} is what actually sets or clears the
     * split — sending it as {@code null} clears both columns together, since a note with no
     * share is meaningless — while {@code split_note} alone can only update the note on a split
     * that already exists.
     *
     * <p>Everything is checked before anything is written, so a refused request changes nothing:
     * one used to save the amount, then refuse the split beside it, leaving an edit that History
     * knew nothing about.
     */
    @PatchMapping("/transactions/{id}")
    @Transactional
    public ResponseEntity<?> update(@PathVariable long id, @RequestBody Map<String, Object> body) {
        var existing = repository.findById(id);
        if (existing.isEmpty()) {
            return ResponseEntity.status(404).body(new ErrorResponse("Transaction not found."));
        }
        // Refund matching won't pair a split charge either: a refund comes off the whole charge, and
        // what others owe on a split is worked out from the whole charge, so the two can't both hold.
        if (body.get("split_share") != null && !refundPairRepository.refundedByPurchase(List.of(id)).isEmpty()) {
            return ResponseEntity.badRequest().body(new ErrorResponse(
                    "This charge has a refund paired with it. Unpair it under Manage → Refunds before splitting."));
        }

        String category = asTrimmedString(body.get("category"));
        String date = asTrimmedString(body.get("date"));
        String description = asTrimmedString(body.get("description"));
        String type = asTrimmedString(body.get("type"));
        Double amount = body.get("amount") instanceof Number n ? n.doubleValue() : null;

        if (category != null && !categoryRepository.exists(category)) {
            return ResponseEntity.badRequest().body(new ErrorResponse(
                    "category must be one of: " + String.join(", ", categoryRepository.findAllNames())));
        }
        if (date != null) {
            try {
                LocalDate.parse(date);
            } catch (DateTimeParseException e) {
                return ResponseEntity.badRequest()
                        .body(new ErrorResponse("date must be in YYYY-MM-DD form, got: " + date));
            }
        }
        if (description != null && description.isEmpty()) {
            return ResponseEntity.badRequest().body(new ErrorResponse("description cannot be empty."));
        }
        // Amounts are stored unsigned, with direction carried by type; a negative or zero
        // amount would silently corrupt every total that sums this column.
        if (amount != null && amount <= 0) {
            return ResponseEntity.badRequest()
                    .body(new ErrorResponse("amount must be greater than zero. Use type to set direction."));
        }
        if (type != null && !TYPES.contains(type)) {
            return ResponseEntity.badRequest()
                    .body(new ErrorResponse("type must be one of: " + String.join(", ", TYPES)));
        }
        if (type != null && !type.equals(existing.get().type())) {
            String link = whatNeedsItsDirection(id);
            if (link != null) return ResponseEntity.badRequest().body(new ErrorResponse(link));
        }

        // The split as this request would leave it.
        boolean editsShare = body.containsKey("split_share");
        boolean editsSplit = editsShare || body.containsKey("split_note");
        Double share = existing.get().splitShare();
        if (editsShare) {
            Object raw = body.get("split_share");
            if (raw != null && !(raw instanceof Number)) {
                return ResponseEntity.badRequest().body(new ErrorResponse("split_share must be a number or null."));
            }
            share = raw instanceof Number n ? n.doubleValue() : null;
        } else if (editsSplit && share == null) {
            return ResponseEntity.badRequest().body(new ErrorResponse("Set split_share before adding a note."));
        }
        double amountAfter = amount != null ? amount : existing.get().amount();
        // Only when one of the two is being set: a share already over the amount, from before this was
        // checked, shouldn't stand in the way of a new category.
        if (share != null && (editsShare || amount != null) && (share < 0 || share > amountAfter)) {
            return ResponseEntity.badRequest().body(new ErrorResponse(editsShare
                    ? "split_share must be between 0 and the transaction amount (" + amountAfter + ")."
                    : String.format(Locale.ROOT, "Your share of this split is %.2f, so the amount can't be less than that."
                            + " Change the split first.", share)));
        }
        String splitNote = share == null ? null
                : asTrimmedString(body.containsKey("split_note") ? body.get("split_note") : existing.get().splitNote());

        // containsKey: present-and-blank clears the note, absent leaves it alone.
        boolean editsNote = body.containsKey("note");
        String note = asTrimmedString(body.get("note"));
        if (note != null && note.length() > MAX_NOTE_LENGTH) {
            return ResponseEntity.badRequest().body(new ErrorResponse("note can be at most " + MAX_NOTE_LENGTH + " characters."));
        }

        boolean editsFields = date != null || description != null || amount != null || type != null;
        if (!editsFields && category == null && !editsSplit && !editsNote) {
            return ResponseEntity.badRequest().body(new ErrorResponse(
                    "Nothing to update. Supply at least one of: category, date, description, amount, type, split_share, split_note, note."));
        }

        if (editsFields) repository.updateFields(id, date, description, amount, type);

        String learnedMerchant = null;
        List<ChangeLogService.MemoryChange> memoryChanges = new ArrayList<>();
        if (category != null) {
            repository.updateCategory(id, category, "user");
            // Use the new description when one was supplied, so memory keys on what the
            // transaction now says rather than what it used to.
            String source = description != null ? description : existing.get().description();
            learnedMerchant = MerchantNormalizer.normalize(source);
            memoryChanges.add(changeLog.memoryBefore(learnedMerchant, category));
            merchantCategoryRepository.remember(learnedMerchant, category, MerchantCategory.SOURCE_USER);
        }

        if (editsSplit) repository.updateSplit(id, share, splitNote == null || splitNote.isEmpty() ? null : splitNote);
        if (editsNote) repository.updateNote(id, note == null || note.isEmpty() ? null : note);

        Transaction updated = repository.findById(id).orElseThrow();
        boolean onlyCategory = category != null && !editsFields && !editsSplit && !editsNote;
        boolean onlyNote = editsNote && category == null && !editsFields && !editsSplit;
        Long changeId = changeLog.recordEdit(onlyCategory ? "category" : "edit",
                onlyCategory
                        ? "\"" + existing.get().description() + "\" → " + category
                        : onlyNote
                        ? (updated.note() == null ? "Removed the note on \"" : "Noted \"") + existing.get().description() + "\""
                        : "Edited \"" + existing.get().description() + "\"",
                List.of(existing.get()), List.of(updated), memoryChanges);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("ok", true);
        response.put("transaction", updated);
        response.put("learnedMerchant", learnedMerchant == null ? "" : learnedMerchant);
        // The History entry, for an Undo beside the edit; null when nothing actually changed.
        response.put("changeId", changeId);
        return ResponseEntity.ok(response);
    }

    /**
     * Why this transaction can't change direction: it's linked to another one as money going out or
     * coming in, and turned around it would still be netted against that. Null when nothing links it.
     */
    private String whatNeedsItsDirection(long id) {
        if (transferPairRepository.confirmedTransactionIds().contains(id)) {
            return "This is half of a transfer. Undo that under Manage → Transfers before changing its type.";
        }
        if (refundPairRepository.confirmedRefundIds().contains(id) || !refundPairRepository.refundedByPurchase(List.of(id)).isEmpty()) {
            return "This is paired as a purchase and its refund. Unpair it under Manage → Refunds before changing its type.";
        }
        if (!splitRepaymentRepository.findTouching(List.of(id)).isEmpty()) {
            return "This has a repayment recorded with it. Undo that under Manage → Repayments before changing its type.";
        }
        return null;
    }

    @DeleteMapping("/transactions/{id}")
    @Transactional
    public ResponseEntity<?> delete(@PathVariable long id) {
        var existing = repository.findById(id);
        int receipts = receiptRepository.transactionIdsWithReceipts(List.of(id)).size();
        if (!repository.deleteById(id)) {
            return ResponseEntity.status(404).body(new ErrorResponse("Transaction not found."));
        }
        Long changeId = changeLog.recordDelete("Deleted \"" + existing.get().description() + "\"", List.of(existing.get()), receipts);
        // No foreign key would do this automatically -- a receipt's bytes are real disk space,
        // unlike an orphaned tag-join row, so this is worth cleaning up explicitly rather than
        // leaving it unreachable forever.
        receiptRepository.delete(id);
        // A pair with one half gone pairs nothing; the surviving half keeps its transfer category.
        transferPairRepository.deleteForTransactions(List.of(id));
        // Likewise a refund: the purchase counts in full again, or the credit as it's filed.
        refundPairRepository.deleteForTransactions(List.of(id));
        // A deleted split charge takes its repayments with it; a deleted credit, the repayment it was.
        splitRepaymentRepository.deleteForTransactions(List.of(id));
        return ResponseEntity.ok(withChangeId(Map.of("ok", true), changeId));
    }

    // --- bulk actions -------------------------------------------------------------

    /**
     * Categorizes several transactions in one request, teaching merchant memory for each one's
     * own description — the same durability a single-transaction category edit gets. Every
     * distinct merchant among the selection is only taught once, even if several selected rows
     * share it.
     */
    @PatchMapping("/transactions/bulk-category")
    @Transactional
    public ResponseEntity<?> bulkCategory(@RequestBody Map<String, Object> body) {
        List<Long> ids = asIdList(body.get("ids"));
        String category = asTrimmedString(body.get("category"));

        if (ids.isEmpty()) {
            return ResponseEntity.badRequest().body(new ErrorResponse("ids is required and must not be empty."));
        }
        if (category == null || category.isEmpty()) {
            return ResponseEntity.badRequest().body(new ErrorResponse("category is required."));
        }
        if (!categoryRepository.exists(category)) {
            return ResponseEntity.badRequest().body(new ErrorResponse(
                    "category must be one of: " + String.join(", ", categoryRepository.findAllNames())));
        }

        List<Transaction> targets = repository.findByIds(ids);
        int updated = repository.updateCategoryBulk(ids, category, MerchantCategory.SOURCE_USER);

        Set<String> taughtMerchants = new LinkedHashSet<>();
        List<ChangeLogService.MemoryChange> memoryChanges = new ArrayList<>();
        for (Transaction t : targets) {
            String merchantKey = MerchantNormalizer.normalize(t.description());
            if (taughtMerchants.add(merchantKey)) {
                memoryChanges.add(changeLog.memoryBefore(merchantKey, category));
                merchantCategoryRepository.remember(merchantKey, category, MerchantCategory.SOURCE_USER);
            }
        }
        Long changeId = changeLog.recordEdit("category",
                "Categorized " + targets.size() + " transaction" + (targets.size() == 1 ? "" : "s") + " as " + category,
                targets, repository.findByIds(ids), memoryChanges);

        return ResponseEntity.ok(withChangeId(Map.of("ok", true, "updated", updated), changeId));
    }

    /** Tags several transactions at once, creating the tag first if this is the first time it's been used. */
    @PostMapping("/transactions/bulk-tags")
    @Transactional
    public ResponseEntity<?> bulkAddTag(@RequestBody Map<String, Object> body) {
        List<Long> ids = asIdList(body.get("ids"));
        String name = asTrimmedString(body.get("name"));

        if (ids.isEmpty()) {
            return ResponseEntity.badRequest().body(new ErrorResponse("ids is required and must not be empty."));
        }
        if (name == null || name.isEmpty()) {
            return ResponseEntity.badRequest().body(new ErrorResponse("name is required."));
        }

        tagRepository.addTagBulk(ids, name);
        return ResponseEntity.ok(Map.of("ok", true, "tagged", ids.size()));
    }

    /**
     * Deletes several transactions at once. A {@code POST} rather than a {@code DELETE}, since
     * the set of ids to remove has to travel as a body and a body on a {@code DELETE} is
     * needlessly contentious for no benefit here.
     */
    @PostMapping("/transactions/bulk-delete")
    @Transactional
    public ResponseEntity<?> bulkDelete(@RequestBody Map<String, Object> body) {
        List<Long> ids = asIdList(body.get("ids"));
        if (ids.isEmpty()) {
            return ResponseEntity.badRequest().body(new ErrorResponse("ids is required and must not be empty."));
        }

        List<Transaction> doomed = repository.findByIds(ids);
        int receipts = receiptRepository.transactionIdsWithReceipts(ids).size();
        int deleted = repository.deleteBulk(ids);
        receiptRepository.deleteBulk(ids);
        Long changeId = changeLog.recordDelete("Deleted " + deleted + " transaction" + (deleted == 1 ? "" : "s"), doomed, receipts);
        transferPairRepository.deleteForTransactions(ids);
        refundPairRepository.deleteForTransactions(ids);
        splitRepaymentRepository.deleteForTransactions(ids);
        return ResponseEntity.ok(withChangeId(Map.of("ok", true, "deleted", deleted), changeId));
    }

    /** Adds the History entry's id -- for an Undo beside the action -- which may be null, so not via Map.of. */
    private static Map<String, Object> withChangeId(Map<String, Object> body, Long changeId) {
        Map<String, Object> response = new LinkedHashMap<>(body);
        response.put("changeId", changeId);
        return response;
    }

    private static List<Long> asIdList(Object value) {
        List<Long> ids = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Number n) ids.add(n.longValue());
            }
        }
        return ids;
    }

    @DeleteMapping("/reset")
    @Transactional
    public Map<String, Object> reset() {
        repository.resetAll();
        receiptRepository.deleteAll();
        transferPairRepository.deleteAll();
        refundPairRepository.deleteAll();
        splitRepaymentRepository.deleteAll();
        duplicateDismissalRepository.deleteAll();
        // Every snapshot in it describes transactions that are gone.
        changeLog.clear();
        return Map.of("ok", true);
    }

    private static String asTrimmedString(Object value) {
        return value instanceof String s ? s.trim() : null;
    }
}
