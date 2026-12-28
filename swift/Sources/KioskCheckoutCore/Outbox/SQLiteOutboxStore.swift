import Foundation
import SQLite3

/// Zero-dependency SQLite3 WAL-mode transactional OutboxStore with normalized per-row tables
/// (`baskets` and `transactions`), `busy_timeout`, `synchronous=FULL`, and iOS file protection.
public actor SQLiteOutboxStore: OutboxStore {
    private final class ConnectionHandle: @unchecked Sendable {
        let pointer: OpaquePointer
        init(pointer: OpaquePointer) {
            self.pointer = pointer
        }
        deinit {
            sqlite3_close_v2(pointer)
        }
    }

    private static let transientDestructor = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
    private let connection: ConnectionHandle
    private let encoder: JSONEncoder
    private let decoder: JSONDecoder

    public init(databaseURL: URL, busyTimeoutMs: Int32 = 5_000) throws {
        let parentDir = databaseURL.deletingLastPathComponent()
        try FileManager.default.createDirectory(at: parentDir, withIntermediateDirectories: true)
        #if os(iOS)
        try? FileManager.default.setAttributes(
            [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication],
            ofItemAtPath: parentDir.path
        )
        #endif

        var handle: OpaquePointer?
        #if os(iOS)
        let flags = SQLITE_OPEN_CREATE | SQLITE_OPEN_READWRITE | SQLITE_OPEN_FULLMUTEX |
            SQLITE_OPEN_FILEPROTECTION_COMPLETEUNTILFIRSTUSERAUTHENTICATION
        #else
        let flags = SQLITE_OPEN_CREATE | SQLITE_OPEN_READWRITE | SQLITE_OPEN_FULLMUTEX
        #endif

        let openCode = sqlite3_open_v2(databaseURL.path, &handle, flags, nil)
        guard openCode == SQLITE_OK, let opened = handle else {
            let msg = handle.flatMap { String(cString: sqlite3_errmsg($0)) } ?? "sqlite3_open_v2 failed (\(openCode))"
            if let handle { sqlite3_close_v2(handle) }
            throw OutboxError.storageFailure(msg)
        }
        let connection = ConnectionHandle(pointer: opened)
        let enc = JSONEncoder()
        enc.outputFormatting = [.sortedKeys]
        self.encoder = enc
        self.decoder = JSONDecoder()

        sqlite3_busy_timeout(opened, max(100, busyTimeoutMs))
        try Self.exec(db: opened, sql: "PRAGMA journal_mode=WAL;")
        try Self.exec(db: opened, sql: "PRAGMA synchronous=FULL;")
        try Self.exec(
            db: opened,
            sql: """
            CREATE TABLE IF NOT EXISTS baskets (
                basket_id TEXT PRIMARY KEY,
                payload TEXT NOT NULL
            );
            CREATE TABLE IF NOT EXISTS transactions (
                idempotency_key TEXT PRIMARY KEY,
                payload TEXT NOT NULL
            );
            """
        )
        self.connection = connection
    }

    public func read() async throws -> OutboxSnapshot {
        try readSnapshotLocked(db: connection.pointer)
    }

    public func update<T: Sendable>(
        _ transform: @Sendable (inout OutboxSnapshot) throws -> T
    ) async throws -> T {
        let db = connection.pointer
        try Self.exec(db: db, sql: "BEGIN IMMEDIATE TRANSACTION;")
        do {
            var snapshot = try readSnapshotLocked(db: db)
            let result = try transform(&snapshot)
            try writeSnapshotLocked(db: db, snapshot: snapshot)
            try Self.exec(db: db, sql: "COMMIT TRANSACTION;")
            return result
        } catch {
            if sqlite3_get_autocommit(db) == 0 {
                _ = try? Self.exec(db: db, sql: "ROLLBACK TRANSACTION;")
            }
            throw error
        }
    }

    private func readSnapshotLocked(db: OpaquePointer) throws -> OutboxSnapshot {
        let baskets: [String: OfflineBasketDraft] = try readMap(db: db, table: "baskets", keyColumn: "basket_id")
        let transactions: [String: OutboxTransactionRecord] = try readMap(db: db, table: "transactions", keyColumn: "idempotency_key")
        return OutboxSnapshot(schemaVersion: 2, baskets: baskets, transactions: transactions)
    }

    private func readMap<V: Decodable>(db: OpaquePointer, table: String, keyColumn: String) throws -> [String: V] {
        var stmt: OpaquePointer?
        let sql = "SELECT \(keyColumn), payload FROM \(table);"
        guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK else {
            throw OutboxError.storageFailure(String(cString: sqlite3_errmsg(db)))
        }
        defer { sqlite3_finalize(stmt) }

        var result: [String: V] = [:]
        while true {
            let step = sqlite3_step(stmt)
            if step == SQLITE_ROW {
                guard let keyCStr = sqlite3_column_text(stmt, 0),
                      let payloadCStr = sqlite3_column_text(stmt, 1)
                else {
                    throw OutboxError.storageFailure("Corrupt NULL column in table \(table)")
                }
                let key = String(cString: keyCStr)
                let payloadStr = String(cString: payloadCStr)
                guard let data = payloadStr.data(using: .utf8) else {
                    throw OutboxError.storageFailure("Invalid UTF-8 payload for key \(key)")
                }
                result[key] = try decoder.decode(V.self, from: data)
            } else if step == SQLITE_DONE {
                break
            } else {
                throw OutboxError.storageFailure(String(cString: sqlite3_errmsg(db)))
            }
        }
        return result
    }

    private func writeSnapshotLocked(db: OpaquePointer, snapshot: OutboxSnapshot) throws {
        try syncMap(db: db, table: "baskets", keyColumn: "basket_id", map: snapshot.baskets)
        try syncMap(db: db, table: "transactions", keyColumn: "idempotency_key", map: snapshot.transactions)
    }

    private func syncMap<V: Encodable>(db: OpaquePointer, table: String, keyColumn: String, map: [String: V]) throws {
        try Self.exec(db: db, sql: "DELETE FROM \(table);")
        let sql = "INSERT INTO \(table) (\(keyColumn), payload) VALUES (?, ?);"
        var stmt: OpaquePointer?
        guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK else {
            throw OutboxError.storageFailure(String(cString: sqlite3_errmsg(db)))
        }
        defer { sqlite3_finalize(stmt) }

        for (key, value) in map {
            let data = try encoder.encode(value)
            guard let jsonString = String(data: data, encoding: .utf8),
                  Int32(exactly: data.count) != nil
            else {
                throw OutboxError.storageFailure("Encoded row exceeds UTF-8/Int32 bounds for key \(key)")
            }
            sqlite3_reset(stmt)
            sqlite3_clear_bindings(stmt)
            guard sqlite3_bind_text(stmt, 1, key, -1, Self.transientDestructor) == SQLITE_OK,
                  sqlite3_bind_text(stmt, 2, jsonString, -1, Self.transientDestructor) == SQLITE_OK,
                  sqlite3_step(stmt) == SQLITE_DONE
            else {
                throw OutboxError.storageFailure(String(cString: sqlite3_errmsg(db)))
            }
        }
    }

    private static func exec(db: OpaquePointer, sql: String) throws {
        var errMsg: UnsafeMutablePointer<CChar>?
        let code = sqlite3_exec(db, sql, nil, nil, &errMsg)
        if code != SQLITE_OK {
            let message = errMsg.map { String(cString: $0) } ?? "SQLite error \(code)"
            if let errMsg { sqlite3_free(errMsg) }
            throw OutboxError.storageFailure(message)
        }
    }
}
