package com.spendinganalyzer.controller;

import com.spendinganalyzer.dto.ErrorResponse;
import com.spendinganalyzer.service.OwedService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

/** Who owes you -- see {@link OwedService}. */
@RestController
@RequestMapping("/api/owed")
public class OwedController {

    private final OwedService service;

    public OwedController(OwedService service) {
        this.service = service;
    }

    /** Split charges with money still to come back, and the total outstanding per currency. */
    @GetMapping
    public OwedService.Owed list(@RequestParam(required = false) Long accountId) {
        return service.list(accountId);
    }

    /** Every payment recorded as money paid back, newest first -- undo one with its {@code ids}. */
    @GetMapping("/repayments")
    public Map<String, Object> history() {
        return Map.of("repayments", service.history());
    }

    /**
     * Records a repayment toward split charge {@code id}. Body, all optional:
     * {@code {"repaymentId": 12}} links the credit it arrived as (its amount and date);
     * otherwise {@code {"amount": 30, "repaidOn": "2026-11-25"}}, defaulting to everything
     * outstanding, today.
     */
    @PostMapping("/{id}/repayments")
    public ResponseEntity<?> record(@PathVariable long id, @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> b = body == null ? Map.of() : body;
        Object rawAmount = b.get("amount");
        if (rawAmount != null && !(rawAmount instanceof Number)) {
            return ResponseEntity.badRequest().body(new ErrorResponse("amount must be a number."));
        }
        Object rawRepayment = b.get("repaymentId");
        if (rawRepayment != null && !(rawRepayment instanceof Number)) {
            return ResponseEntity.badRequest().body(new ErrorResponse("repaymentId must be a transaction id."));
        }
        Object rawDate = b.get("repaidOn");
        try {
            long recorded = service.record(id,
                    rawAmount == null ? null : ((Number) rawAmount).doubleValue(),
                    rawRepayment == null ? null : ((Number) rawRepayment).longValue(),
                    rawDate instanceof String s ? s : null);
            return ResponseEntity.ok(Map.of("ok", true, "id", recorded));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(404).body(new ErrorResponse(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(new ErrorResponse(e.getMessage()));
        }
    }

    /**
     * Settles several split charges at once -- someone paying for a few splits together. Body:
     * {@code {"transactionIds": [3, 9], "repaymentId": 12}} spreads that credit over them, oldest
     * first; without {@code repaymentId} each is paid back in full on {@code repaidOn} (default today).
     */
    @PostMapping("/settle")
    public ResponseEntity<?> settle(@RequestBody Map<String, Object> body) {
        List<Long> ids = new java.util.ArrayList<>();
        if (body.get("transactionIds") instanceof List<?> list) {
            for (Object o : list) if (o instanceof Number n) ids.add(n.longValue());
        }
        Object rawRepayment = body.get("repaymentId");
        if (rawRepayment != null && !(rawRepayment instanceof Number)) {
            return ResponseEntity.badRequest().body(new ErrorResponse("repaymentId must be a transaction id."));
        }
        try {
            List<Long> recorded = service.settle(ids, rawRepayment == null ? null : ((Number) rawRepayment).longValue(),
                    body.get("repaidOn") instanceof String s ? s : null);
            return ResponseEntity.ok(Map.of("ok", true, "ids", recorded));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(404).body(new ErrorResponse(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(new ErrorResponse(e.getMessage()));
        }
    }

    /** Takes several repayments back together -- the Undo after settling. Body: {@code {"ids": [..]}}. */
    @PostMapping("/repayments/undo")
    public Map<String, Object> undoAll(@RequestBody Map<String, Object> body) {
        List<Long> ids = new java.util.ArrayList<>();
        if (body.get("ids") instanceof List<?> list) {
            for (Object o : list) if (o instanceof Number n) ids.add(n.longValue());
        }
        return Map.of("ok", true, "undone", service.undoAll(ids));
    }

    /** Takes a recorded repayment back -- the Undo beside it. */
    @DeleteMapping("/repayments/{repaymentRecordId}")
    public ResponseEntity<?> undo(@PathVariable long repaymentRecordId) {
        return service.undo(repaymentRecordId)
                ? ResponseEntity.ok(Map.of("ok", true))
                : ResponseEntity.status(404).body(new ErrorResponse("No such repayment."));
    }
}
