-- A private plan or list is visible only to the user who created it. Its
-- sections and tasks are as visible as it is. Everything that existed before
-- this migration stays shared.
ALTER TABLE plan ADD COLUMN private INTEGER NOT NULL DEFAULT 0 CHECK (private IN (0, 1));

ALTER TABLE list ADD COLUMN private INTEGER NOT NULL DEFAULT 0 CHECK (private IN (0, 1));

-- Publishing is one-way: something others have seen can't be made private.
CREATE TRIGGER plan_stays_public BEFORE UPDATE OF private ON plan
  WHEN OLD.private = 0 AND NEW.private <> 0
  BEGIN SELECT RAISE(ABORT, 'a public plan cannot be made private'); END;

CREATE TRIGGER list_stays_public BEFORE UPDATE OF private ON list
  WHEN OLD.private = 0 AND NEW.private <> 0
  BEGIN SELECT RAISE(ABORT, 'a public list cannot be made private'); END;
