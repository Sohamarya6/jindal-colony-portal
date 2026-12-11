-- Employees allowed to use the quarter section (request / shift a quarter, see their quarter).
-- While this table is EMPTY nobody is restricted. Once it has rows, only these employee codes (plus admins) can use it.
CREATE TABLE IF NOT EXISTS quarter_access (
  emp_code VARCHAR(100) NOT NULL,
  added_date DATETIME DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (emp_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
