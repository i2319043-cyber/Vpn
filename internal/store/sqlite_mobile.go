//go:build android || ios

package store

import (
	"database/sql"
	"errors"
)

func isSQLitePath(p string) bool {
	return false
}

func openSQLiteDB(dbPath string) (*sql.DB, error) {
	return nil, errors.New("sqlite server backend disabled on mobile client target")
}

func (s *Store) loadFromSQLiteLocked() (bool, error) {
	return false, errors.New("sqlite server backend disabled on mobile client target")
}

func (s *Store) saveToSQLiteLocked() error {
	return errors.New("sqlite server backend disabled on mobile client target")
}
