package com.spendinganalyzer.controller;

import com.spendinganalyzer.model.Category;
import com.spendinganalyzer.model.FilterPreset;
import com.spendinganalyzer.model.ParsedTransaction;
import com.spendinganalyzer.repository.CategoryRepository;
import com.spendinganalyzer.repository.FilterPresetRepository;
import com.spendinganalyzer.repository.TransactionRepository;
import com.spendinganalyzer.service.ChangeLogService;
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

/**
 * No dedicated test file for {@link CategoryController} existed before this one -- category
 * rename/delete cascades were only exercised incidentally through {@code BudgetControllerTest}.
 * This covers that gap plus the category-group field these tests were written alongside.
 */
@SpringBootTest
@ActiveProfiles("test")
@Transactional
class CategoryControllerTest {

    @Autowired
    private TransactionRepository transactions;

    @Autowired
    private FilterPresetRepository presets;

    @Autowired
    private ChangeLogService changeLog;
    @Autowired
    private CategoryController controller;

    @Autowired
    private CategoryRepository categories;

    private static Map<String, Object> body(Object... kv) {
        Map<String, Object> map = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            map.put((String) kv[i], kv[i + 1]);
        }
        return map;
    }

    // --- creating -----------------------------------------------------------------

    @Test
    @DisplayName("a newly created category has no group")
    void createdCategoryHasNoGroup() {
        Category hobbies = categories.create("Hobbies", false, false);

        assertThat(hobbies.groupName()).isNull();
    }

    // --- setting a group ------------------------------------------------------------

    @Test
    @DisplayName("sets a group on a category")
    void setsAGroup() {
        Category hobbies = categories.create("Hobbies", false, false);

        controller.update(hobbies.id(), body("group_name", "Personal"));

        assertThat(categories.findById(hobbies.id())).get()
                .extracting(Category::groupName).isEqualTo("Personal");
    }

    @Test
    @DisplayName("a group can be set on a built-in category, unlike renaming")
    void groupCanBeSetOnABuiltIn() {
        Category groceries = categories.findAll().stream()
                .filter(c -> c.name().equals("Groceries")).findFirst().orElseThrow();

        ResponseEntity<?> response = controller.update(groceries.id(), body("group_name", "Food"));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(categories.findById(groceries.id())).get()
                .extracting(Category::groupName).isEqualTo("Food");
    }

    @Test
    @DisplayName("an explicit null clears an existing group")
    void explicitNullClearsGroup() {
        Category hobbies = categories.create("Hobbies", false, false);
        controller.update(hobbies.id(), body("group_name", "Personal"));

        controller.update(hobbies.id(), body("group_name", null));

        assertThat(categories.findById(hobbies.id())).get()
                .extracting(Category::groupName).isNull();
    }

    @Test
    @DisplayName("a blank group name clears it the same way null does")
    void blankGroupNameClears() {
        Category hobbies = categories.create("Hobbies", false, false);
        controller.update(hobbies.id(), body("group_name", "Personal"));

        controller.update(hobbies.id(), body("group_name", "  "));

        assertThat(categories.findById(hobbies.id())).get()
                .extracting(Category::groupName).isNull();
    }

    @Test
    @DisplayName("a rename that never mentions the group leaves it untouched")
    void renameLeavesGroupUntouched() {
        Category hobbies = categories.create("Hobbies", false, false);
        controller.update(hobbies.id(), body("group_name", "Personal"));

        controller.update(hobbies.id(), body("name", "Hobbies & Crafts"));

        assertThat(categories.findById(hobbies.id())).get()
                .extracting(Category::name, Category::groupName)
                .containsExactly("Hobbies & Crafts", "Personal");
    }

    @Test
    @DisplayName("a flags-only update leaves the group untouched")
    void flagsOnlyUpdateLeavesGroupUntouched() {
        Category hobbies = categories.create("Hobbies", false, false);
        controller.update(hobbies.id(), body("group_name", "Personal"));

        controller.update(hobbies.id(), body("is_income", true));

        assertThat(categories.findById(hobbies.id())).get()
                .extracting(Category::isIncome, Category::groupName)
                .containsExactly(true, "Personal");
    }

    @Test
    @DisplayName("the detailed list includes each category's group")
    void listIncludesGroup() {
        Category hobbies = categories.create("Hobbies", false, false);
        controller.update(hobbies.id(), body("group_name", "Personal"));

        @SuppressWarnings("unchecked")
        var detailed = (java.util.List<CategoryController.CategoryWithCount>) controller.list().get("detailed");

        assertThat(detailed).filteredOn(c -> c.name().equals("Hobbies"))
                .extracting(CategoryController.CategoryWithCount::group_name)
                .containsExactly("Personal");
    }

    // --- setting a color ------------------------------------------------------------

    @Test
    @DisplayName("a newly created category has no color")
    void createdCategoryHasNoColor() {
        Category hobbies = categories.create("Hobbies", false, false);

        assertThat(hobbies.color()).isNull();
    }

    @Test
    @DisplayName("sets a color on a category")
    void setsAColor() {
        Category hobbies = categories.create("Hobbies", false, false);

        controller.update(hobbies.id(), body("color", "#4f46e5"));

        assertThat(categories.findById(hobbies.id())).get()
                .extracting(Category::color).isEqualTo("#4f46e5");
    }

    @Test
    @DisplayName("a color can be set on a built-in category, unlike renaming")
    void colorCanBeSetOnABuiltIn() {
        Category groceries = categories.findAll().stream()
                .filter(c -> c.name().equals("Groceries")).findFirst().orElseThrow();

        ResponseEntity<?> response = controller.update(groceries.id(), body("color", "#22c55e"));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(categories.findById(groceries.id())).get()
                .extracting(Category::color).isEqualTo("#22c55e");
    }

    @Test
    @DisplayName("an explicit null clears an existing color")
    void explicitNullClearsColor() {
        Category hobbies = categories.create("Hobbies", false, false);
        controller.update(hobbies.id(), body("color", "#4f46e5"));

        controller.update(hobbies.id(), body("color", null));

        assertThat(categories.findById(hobbies.id())).get()
                .extracting(Category::color).isNull();
    }

    @Test
    @DisplayName("a blank color clears it the same way null does")
    void blankColorClears() {
        Category hobbies = categories.create("Hobbies", false, false);
        controller.update(hobbies.id(), body("color", "#4f46e5"));

        controller.update(hobbies.id(), body("color", "  "));

        assertThat(categories.findById(hobbies.id())).get()
                .extracting(Category::color).isNull();
    }

    @Test
    @DisplayName("a rename that never mentions color leaves it untouched")
    void renameLeavesColorUntouched() {
        Category hobbies = categories.create("Hobbies", false, false);
        controller.update(hobbies.id(), body("color", "#4f46e5"));

        controller.update(hobbies.id(), body("name", "Hobbies & Crafts"));

        assertThat(categories.findById(hobbies.id())).get()
                .extracting(Category::name, Category::color)
                .containsExactly("Hobbies & Crafts", "#4f46e5");
    }

    @Test
    @DisplayName("rejects a color that isn't a hex code")
    void rejectsMalformedColor() {
        Category hobbies = categories.create("Hobbies", false, false);

        ResponseEntity<?> response = controller.update(hobbies.id(), body("color", "blue"));

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(categories.findById(hobbies.id())).get().extracting(Category::color).isNull();
    }

    @Test
    @DisplayName("the detailed list includes each category's color")
    void listIncludesColor() {
        Category hobbies = categories.create("Hobbies", false, false);
        controller.update(hobbies.id(), body("color", "#4f46e5"));

        @SuppressWarnings("unchecked")
        var detailed = (java.util.List<CategoryController.CategoryWithCount>) controller.list().get("detailed");

        assertThat(detailed).filteredOn(c -> c.name().equals("Hobbies"))
                .extracting(CategoryController.CategoryWithCount::color)
                .containsExactly("#4f46e5");
    }

    // --- renaming and deleting ----------------------------------------------------------

    private String fallbackOfDeleted(boolean income, boolean transfer, String type) {
        String name = "Custom " + income + transfer;
        Category custom = categories.create(name, income, transfer);
        transactions.insertBatch(List.of(new ParsedTransaction("2026-06-01", "ONE", 500, type, name)), "category-test-" + name, 1L);

        controller.delete(custom.id());

        return transactions.findByIds(transactions.idsInBatch("category-test-" + name)).get(0).category();
    }

    @Test
    @DisplayName("a deleted category's transactions move to the built-in category of the same kind, so no total changes")
    void deletedCategoryKeepsItsKind() {
        assertThat(fallbackOfDeleted(false, false, "debit")).isEqualTo("Other");
        assertThat(fallbackOfDeleted(false, true, "debit")).isEqualTo("Transfer");
        assertThat(fallbackOfDeleted(true, false, "credit")).isEqualTo("Income");
    }

    @Test
    @DisplayName("a saved filter follows its category through a rename, a delete, and undoing either")
    void savedFilterFollowsItsCategory() {
        Category hobby = categories.create("Hobby", false, false);
        long preset = presets.upsert("Hobby spend", "Hobby", null, null, null, null, null).id();

        controller.update(hobby.id(), body("name", "Hobbies"));
        assertThat(presets.findById(preset)).get().extracting(FilterPreset::category).isEqualTo("Hobbies");
        changeLog.undo(changeLog.recent(1).get(0).id());
        assertThat(presets.findById(preset)).get().extracting(FilterPreset::category).isEqualTo("Hobby");

        controller.delete(hobby.id());
        assertThat(presets.findById(preset)).get().extracting(FilterPreset::category).isEqualTo("Other");
        changeLog.undo(changeLog.recent(1).get(0).id());
        assertThat(presets.findById(preset)).get().extracting(FilterPreset::category).isEqualTo("Hobby");
    }
}
