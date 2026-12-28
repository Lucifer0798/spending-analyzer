-- Statements with the day first were read month first until now, so 25/12/2026 was stored as 2026-25-12
-- and 03/12/2026, in the same file, as 2026-03-12. This turns those imports the right way around.
--
-- Only where the import itself shows it: at least one of its dates is in a month that doesn't exist,
-- and every one of them makes sense with day and month swapped. An import with any date that wouldn't
-- was in some other order, or has been corrected by hand since, and is left alone -- as is one with no
-- impossible date in it, which can't be told from a month-first statement.
UPDATE transactions
SET date = substr(date, 1, 5) || substr(date, 9, 2) || '-' || substr(date, 6, 2)
WHERE upload_batch_id IN (
    SELECT upload_batch_id
    FROM transactions
    GROUP BY upload_batch_id
    HAVING MAX(CAST(substr(date, 6, 2) AS INTEGER)) > 12
       AND MAX(CAST(substr(date, 6, 2) AS INTEGER)) <= 31
       AND MAX(CAST(substr(date, 9, 2) AS INTEGER)) <= 12
);
