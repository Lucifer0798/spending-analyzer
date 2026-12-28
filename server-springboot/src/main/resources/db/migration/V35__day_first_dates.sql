-- Statements with the day first were read month first until now, so 25/12/2026 was stored as 2026-25-12
-- and 03/12/2026, in the same file, as 2026-03-12. This turns those the right way around.
--
-- A date in a month that doesn't exist can only be one of these. The other dates of its import go the
-- same way, provided every one of them makes sense with day and month swapped: if any doesn't, the
-- import wasn't all day first (or was partly corrected by hand), and can't vouch for the rest.
--
-- History keeps whole rows, for Undo. So it still has the rows deleted since, which say as much about
-- their import as the ones left, and it knows which dates were corrected by hand: those stay. Its copies
-- are put right too, or undoing an old delete would bring an impossible date back.
--
-- BackupService runs this again after a restore, as the backup may be older than this.

-- Each row in History as it was before a change, with the date the change gave it.
CREATE TEMP TABLE copies AS
SELECT entry.id AS entry_id,
       json_extract(changed.value, '$.before.id') AS id,
       json_extract(changed.value, '$.before.upload_batch_id') AS batch,
       json_extract(changed.value, '$.before.date') AS date,
       json_extract(changed.value, '$.after.date') AS date_after,
       entry.undone_at
FROM change_log entry, json_each(entry.payload, '$.rows') changed;

CREATE TEMP TABLE corrected AS
SELECT DISTINCT id FROM copies WHERE date_after <> date AND undone_at IS NULL;

-- Every date an imported row is known to have had, taken apart as it was stored.
CREATE TEMP TABLE dates AS
SELECT id, batch, date,
       CAST(substr(date, 6, 2) AS INTEGER) AS month,
       CAST(substr(date, 9, 2) AS INTEGER) AS day
FROM (SELECT id, upload_batch_id AS batch, date FROM transactions UNION SELECT id, batch, date FROM copies);

CREATE TEMP TABLE misread AS
SELECT batch FROM dates
WHERE id NOT IN (SELECT id FROM corrected)
GROUP BY batch
HAVING MAX(month) BETWEEN 13 AND 31 AND MAX(day) <= 12;

CREATE TEMP TABLE turned (id INTEGER, date TEXT, right_date TEXT, PRIMARY KEY (id, date));
INSERT INTO turned
SELECT id, date, substr(date, 1, 5) || substr(date, 9, 2) || '-' || substr(date, 6, 2)
FROM dates
WHERE (month BETWEEN 13 AND 31 AND day <= 12)
   OR (batch IN (SELECT batch FROM misread) AND id NOT IN (SELECT id FROM corrected));

UPDATE transactions SET date = turned.right_date
FROM turned WHERE turned.id = transactions.id AND turned.date = transactions.date;

-- Money paid back has the date of the credit it came as.
UPDATE split_repayments SET repaid_on = turned.right_date
FROM turned WHERE turned.id = split_repayments.repayment_id AND turned.date = split_repayments.repaid_on;

UPDATE change_log SET payload = json_set(payload, '$.rows', json((
    SELECT json_group_array(json(json_replace(changed.value,
        '$.before.date', COALESCE(before.right_date, json_extract(changed.value, '$.before.date')),
        '$.after.date', COALESCE(after.right_date, json_extract(changed.value, '$.after.date')))))
    FROM json_each(change_log.payload, '$.rows') changed
    LEFT JOIN turned before ON before.id = json_extract(changed.value, '$.before.id')
                           AND before.date = json_extract(changed.value, '$.before.date')
    LEFT JOIN turned after ON after.id = json_extract(changed.value, '$.after.id')
                          AND after.date = json_extract(changed.value, '$.after.date'))))
WHERE id IN (SELECT entry_id FROM copies JOIN turned USING (id, date));

DROP TABLE copies;
DROP TABLE corrected;
DROP TABLE dates;
DROP TABLE misread;
DROP TABLE turned;
