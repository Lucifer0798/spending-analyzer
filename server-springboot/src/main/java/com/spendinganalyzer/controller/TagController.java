package com.spendinganalyzer.controller;

import com.spendinganalyzer.dto.ErrorResponse;
import com.spendinganalyzer.repository.FilterPresetRepository;
import com.spendinganalyzer.repository.TagRepository;
import com.spendinganalyzer.repository.TagRepository.TagUsage;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * Every tag on record, for a filter dropdown or autocomplete list — tagging and untagging a
 * specific transaction lives on {@code /api/transactions/{id}/tags} instead, the same split
 * merchant memory and recurring overrides follow: set in context, managed centrally.
 */
@RestController
@RequestMapping("/api/tags")
public class TagController {

    private final TagRepository tags;
    private final FilterPresetRepository presets;

    public TagController(TagRepository tags, FilterPresetRepository presets) {
        this.tags = tags;
        this.presets = presets;
    }

    @GetMapping
    public List<TagUsage> list() {
        return tags.findAllWithCounts();
    }

    /**
     * Deletes a tag everywhere it's applied — the tag itself, not just one transaction's use of it. By
     * parameter rather than path, as when untagging a transaction: a "/" in a name can't go in a path.
     */
    @DeleteMapping
    @Transactional
    public ResponseEntity<?> delete(@RequestParam String name) {
        if (!tags.exists(name)) {
            return ResponseEntity.status(404).body(new ErrorResponse("Tag not found."));
        }
        int untagged = tags.deleteByName(name);
        presets.clearTagReference(name);
        return ResponseEntity.ok(Map.of("ok", true, "transactionsUntagged", untagged));
    }
}
