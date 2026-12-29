-- Rows the application needs on a new database. Existing values are kept.
INSERT IGNORE INTO tbl_configuration (name, value) VALUES
  ('nameTable1',     'Table 1'),
  ('nameTable2',     'Table 2'),
  ('nameTable3',     'Table 3'),
  ('numberOfTables', '3');

INSERT IGNORE INTO tbl_timer (id, lastRequestedTimerStart) VALUES
  (1, '2017-04-24 12:37:51');
