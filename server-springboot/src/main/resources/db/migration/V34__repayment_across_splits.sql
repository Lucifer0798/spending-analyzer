-- One payment can settle several splits: a single Zelle from Sam covering two dinners is recorded as
-- one split_repayments row per dinner, each with its share of the credit. So a credit is no longer
-- limited to one row; what's allocated from it never exceeds its amount (checked by OwedService).
DROP INDEX idx_split_repayments_repayment;
CREATE INDEX idx_split_repayments_repayment ON split_repayments(repayment_id) WHERE repayment_id IS NOT NULL;
