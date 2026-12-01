//go:build !android && !ios

package store

import (
	"database/sql"
	"encoding/json"
	"fmt"
	"strings"

	_ "github.com/mattn/go-sqlite3"
)

func openSQLiteDB(dbPath string) (*sql.DB, error) {
	dsn := fmt.Sprintf("file:%s?_journal_mode=WAL&_busy_timeout=5000&_synchronous=NORMAL", dbPath)
	db, err := sql.Open("sqlite3", dsn)
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1) // SQLite single-writer serialized safety

	schema := `
	CREATE TABLE IF NOT EXISTS kv_settings (
		key TEXT PRIMARY KEY,
		val_json TEXT NOT NULL
	);
	CREATE TABLE IF NOT EXISTS peers (
		id TEXT PRIMARY KEY,
		subscription_token TEXT NOT NULL,
		telegram_id INTEGER NOT NULL DEFAULT 0,
		val_json TEXT NOT NULL
	);
	CREATE TABLE IF NOT EXISTS nodes (
		id TEXT PRIMARY KEY,
		val_json TEXT NOT NULL
	);
	CREATE TABLE IF NOT EXISTS orders (
		id TEXT PRIMARY KEY,
		telegram_id INTEGER NOT NULL DEFAULT 0,
		status TEXT NOT NULL,
		created_at INTEGER NOT NULL,
		val_json TEXT NOT NULL
	);
	CREATE TABLE IF NOT EXISTS promos (
		id TEXT PRIMARY KEY,
		code TEXT NOT NULL,
		val_json TEXT NOT NULL
	);
	CREATE TABLE IF NOT EXISTS broadcasts (
		id TEXT PRIMARY KEY,
		status TEXT NOT NULL,
		created_at INTEGER NOT NULL,
		val_json TEXT NOT NULL
	);
	`
	if _, err := db.Exec(schema); err != nil {
		_ = db.Close()
		return nil, fmt.Errorf("init sqlite schema: %w", err)
	}
	return db, nil
}

func isSQLitePath(p string) bool {
	lower := strings.ToLower(p)
	return strings.HasSuffix(lower, ".db") || strings.HasSuffix(lower, ".sqlite") || strings.HasSuffix(lower, ".sqlite3")
}

func (s *Store) loadFromSQLiteLocked() (bool, error) {
	var rawSettings string
	err := s.db.QueryRow(`SELECT val_json FROM kv_settings WHERE key = 'server_settings'`).Scan(&rawSettings)
	if err == sql.ErrNoRows {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	if err := json.Unmarshal([]byte(rawSettings), &s.settings); err != nil {
		return false, err
	}

	peerRows, err := s.db.Query(`SELECT val_json FROM peers`)
	if err != nil {
		return false, err
	}
	defer peerRows.Close()
	for peerRows.Next() {
		var raw string
		if err := peerRows.Scan(&raw); err == nil {
			var p Peer
			if json.Unmarshal([]byte(raw), &p) == nil {
				s.peers[p.ID] = &p
			}
		}
	}

	nodeRows, err := s.db.Query(`SELECT val_json FROM nodes`)
	if err != nil {
		return false, err
	}
	defer nodeRows.Close()
	for nodeRows.Next() {
		var raw string
		if err := nodeRows.Scan(&raw); err == nil {
			var n VPNNode
			if json.Unmarshal([]byte(raw), &n) == nil {
				s.nodes[n.ID] = &n
			}
		}
	}

	orderRows, err := s.db.Query(`SELECT val_json FROM orders ORDER BY created_at DESC LIMIT 500`)
	if err != nil {
		return false, err
	}
	defer orderRows.Close()
	for orderRows.Next() {
		var raw string
		if err := orderRows.Scan(&raw); err == nil {
			var o PaymentOrder
			if json.Unmarshal([]byte(raw), &o) == nil {
				s.orders[o.ID] = &o
			}
		}
	}

	if promoRows, err := s.db.Query(`SELECT val_json FROM promos`); err == nil {
		defer promoRows.Close()
		for promoRows.Next() {
			var raw string
			if promoRows.Scan(&raw) == nil {
				var pr PromoCode
				if json.Unmarshal([]byte(raw), &pr) == nil {
					s.promos[pr.ID] = &pr
				}
			}
		}
	}

	if bcRows, err := s.db.Query(`SELECT val_json FROM broadcasts ORDER BY created_at DESC LIMIT 100`); err == nil {
		defer bcRows.Close()
		for bcRows.Next() {
			var raw string
			if bcRows.Scan(&raw) == nil {
				var bc BroadcastTask
				if json.Unmarshal([]byte(raw), &bc) == nil {
					s.broadcasts[bc.ID] = &bc
				}
			}
		}
	}

	return true, nil
}

func (s *Store) saveToSQLiteLocked() error {
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer func() { _ = tx.Rollback() }()

	stJSON, err := json.Marshal(s.settings)
	if err != nil {
		return err
	}
	if _, err := tx.Exec(`INSERT OR REPLACE INTO kv_settings(key, val_json) VALUES ('server_settings', ?)`, string(stJSON)); err != nil {
		return err
	}

	if _, err := tx.Exec(`DELETE FROM peers`); err != nil {
		return err
	}
	for _, p := range s.peers {
		raw, _ := json.Marshal(p)
		if _, err := tx.Exec(`INSERT INTO peers(id, subscription_token, telegram_id, val_json) VALUES (?, ?, ?, ?)`,
			p.ID, p.SubscriptionToken, p.TelegramUserID, string(raw)); err != nil {
			return err
		}
	}

	if _, err := tx.Exec(`DELETE FROM nodes`); err != nil {
		return err
	}
	for _, n := range s.nodes {
		raw, _ := json.Marshal(n)
		if _, err := tx.Exec(`INSERT INTO nodes(id, val_json) VALUES (?, ?)`, n.ID, string(raw)); err != nil {
			return err
		}
	}

	for _, o := range s.orders {
		raw, _ := json.Marshal(o)
		if _, err := tx.Exec(`INSERT OR REPLACE INTO orders(id, telegram_id, status, created_at, val_json) VALUES (?, ?, ?, ?, ?)`,
			o.ID, o.TelegramUserID, o.Status, o.CreatedAt.Unix(), string(raw)); err != nil {
			return err
		}
	}

	if _, err := tx.Exec(`DELETE FROM promos`); err != nil {
		return err
	}
	for _, pr := range s.promos {
		raw, _ := json.Marshal(pr)
		if _, err := tx.Exec(`INSERT INTO promos(id, code, val_json) VALUES (?, ?, ?)`,
			pr.ID, pr.Code, string(raw)); err != nil {
			return err
		}
	}

	for _, bc := range s.broadcasts {
		raw, _ := json.Marshal(bc)
		if _, err := tx.Exec(`INSERT OR REPLACE INTO broadcasts(id, status, created_at, val_json) VALUES (?, ?, ?, ?)`,
			bc.ID, bc.Status, bc.CreatedAt.Unix(), string(raw)); err != nil {
			return err
		}
	}

	s.dirty = false
	return tx.Commit()
}
