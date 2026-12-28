#if canImport(BackgroundTasks) && os(iOS)
import BackgroundTasks
import Foundation
import os
import KioskCheckoutCore

/// Thin iOS/iPadOS BGProcessingTask adapter for periodic background outbox reconciliation
/// with once-only completion semantics and strict Swift 6 concurrency safety.
public final class BackgroundReconciliationScheduler: Sendable {
    private final class TaskCompletionGate: @unchecked Sendable {
        private let lock = OSAllocatedUnfairLock(initialState: false)
        private let task: BGProcessingTask

        init(task: BGProcessingTask) {
            self.task = task
        }

        func complete(success: Bool) {
            let shouldComplete = lock.withLock { alreadyCompleted -> Bool in
                if alreadyCompleted { return false }
                alreadyCompleted = true
                return true
            }
            guard shouldComplete else { return }
            task.expirationHandler = nil
            task.setTaskCompleted(success: success)
        }
    }

    public let taskIdentifier: String
    private let reconciler: OutboxReconciler

    public init(taskIdentifier: String, reconciler: OutboxReconciler) {
        self.taskIdentifier = taskIdentifier
        self.reconciler = reconciler
    }

    @discardableResult
    public func register() -> Bool {
        BGTaskScheduler.shared.register(forTaskWithIdentifier: taskIdentifier, using: nil) { [reconciler] task in
            guard let processingTask = task as? BGProcessingTask else {
                task.setTaskCompleted(success: false)
                return
            }
            let gate = TaskCompletionGate(task: processingTask)
            let work = Task {
                do {
                    let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
                    let report = try await reconciler.reconcileDue(nowEpochMs: nowMs)
                    let allSettled = report.rescheduledCount == 0 && report.skippedNotDueCount == 0
                    gate.complete(success: !Task.isCancelled && allSettled)
                } catch {
                    gate.complete(success: false)
                }
            }
            processingTask.expirationHandler = {
                work.cancel()
                gate.complete(success: false)
            }
        }
    }

    public func scheduleNext(earliestBeginDate: Date? = nil) throws {
        let request = BGProcessingTaskRequest(identifier: taskIdentifier)
        request.requiresNetworkConnectivity = true
        request.earliestBeginDate = earliestBeginDate
        try BGTaskScheduler.shared.submit(request)
    }
}
#endif
