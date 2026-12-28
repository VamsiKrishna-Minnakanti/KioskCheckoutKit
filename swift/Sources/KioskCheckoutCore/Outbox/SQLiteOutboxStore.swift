import Foundation
import SQLite3

/// Zero-dependency SQLite3 WAL-mode transactional OutboxStore for iOS, iPadOS, and macOS kiosks.
public actor SQLiteOutboxStore: OutboxStore {
    private final class ConnectionHandle: @unchecked Sendable {
        let pointer: OpaquePointer
        init(pointer: OpaquePointer) {
            self.pointer = pointer
        }
        deinit {
            sqlite3_close(pointer)
        }
    }

    private static let transientDestructor = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
    private let connection: ConnectionHandle
    private let encoder: JSONEncoder
    private let decoder: JSONDecoder

    public init(databaseURL: URL) throws {
        let parentDir = databaseURL.deletingLastPathComponent()
        try FileManager.default.createDirectory(at: parentDir, withIntermediateDirectories: true)

        var handle: OpaquePointer?
        let flags = SQLITE_OPEN_CREATE | SQLITE_OPEN_READWRITE | SQLITE_OPEN_FULLMUTEX
        let openCode = sqlite3_open_v2(databaseURL.path, &handle, flags, nil)
        guard openCode == SQLITE_OK, let opened = handle else {
            let msg = handle.flatMap { String(cString: sqlite3_errmsg($0)) } ?? "sqlite3_open_v2 failed (\(openCode))"
            if let handle { sqlite3_close(handle) }
            throw OutboxError.storageFailure(msg)
        }
        let connection = ConnectionHandle(pointer: opened)
        let enc = JSONEncoder()
        enc.outputFormatting = [.sortedKeys]
        self.encoder = enc
        self.decoder = JSONDecoder()

        try Self.exec(db: opened, sql: "PRAGMA journal_mode=WAL;")
        try Self.exec(db: opened, sql: "PRAGMA synchronous=FULL;")
        try Self.exec(
            db: opened,
            sql: """
            CREATE TABLE IF NOT EXISTS outbox_state (
                id INTEGER PRIMARY KEY CHECK (id = 1),
                payload BLOB NOT NULL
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
            _ = try? Self.exec(db: db, sql: "ROLLBACK TRANSACTION;")
            throw error
        }
    }

    private func readSnapshotLocked(db: OpaquePointer) throws -> OutboxSnapshot {
        var stmt: OpaquePointer?
        let sql = "SELECT payload FROM outbox_state WHERE id = 1;"
        guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK else {
            throw OutboxError.storageFailure(String(cString: sqlite3_errmsg(db)))
        }
        defer { sqlite3_finalize(stmt) }

        let step = sqlite3_step(stmt)
        if step == SQLITE_ROW {
            guard let bytes = sqlite3_column_blob(stmt, 0) else {
                return OutboxSnapshot()
            }
            let count = Int(sqlite3_column_bytes(stmt, 0))
            let data = Data(bytes: bytes, count: count)
            return try decoder.decode(OutboxSnapshot.self, from: data)
        } else if step == SQLITE_DONE {
            return OutboxSnapshot()
        } else {
            throw OutboxError.storageFailure(String(cString: sqlite3_errmsg(db)))
        }
    }

    private func writeSnapshotLocked(db: OpaquePointer, snapshot: OutboxSnapshot) throws {
        let data = try encoder.encode(snapshot)
        var stmt: OpaquePointer?
        let sql = "INSERT INTO outbox_state (id, payload) VALUES (1, ?) ON CONFLICT(id) DO UPDATE SET payload = excluded.payload;"
        guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK else {
            throw OutboxError.storageFailure(String(cString: sqlite3_errmsg(db)))
        }
        defer { sqlite3_finalize(stmt) }

        let bindResult = data.withUnsafeBytes { rawBuffer -> Int32 in
            sqlite3_bind_blob(stmt, 1, rawBuffer.baseAddress, Int32(rawBuffer.count), Self.transientDestructor)
        }
        guard bindResult == SQLITE_OK else {
            throw OutboxError.storageFailure(String(cString: sqlite3_errmsg(db)))
        }
        guard sqlite3_step(stmt) == SQLITE_DONE else {
            throw OutboxError.storageFailure(String(cString: sqlite3_errmsg(db)))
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
