#if canImport(BackgroundTasks) && os(iOS)
import BackgroundTasks
import Foundation
import KioskCheckoutCore

/// Thin iOS/iPadOS BGProcessingTask adapter for periodic background outbox reconciliation.
public final class BackgroundReconciliationScheduler: Sendable {
    public let taskIdentifier: String
    private let reconciler: OutboxReconciler

    public init(taskIdentifier: String, reconciler: OutboxReconciler) {
        self.taskIdentifier = taskIdentifier
        self.reconciler = reconciler
    }

    public func register() {
        BGTaskScheduler.shared.register(forTaskWithIdentifier: taskIdentifier, using: nil) { [reconciler] task in
            guard let processingTask = task as? BGProcessingTask else {
                task.setTaskCompleted(success: false)
                return
            }
            let work = Task {
                do {
                    let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
                    _ = try await reconciler.reconcileDue(nowEpochMs: nowMs)
                    processingTask.setTaskCompleted(success: true)
                } catch {
                    processingTask.setTaskCompleted(success: false)
                }
            }
            processingTask.expirationHandler = {
                work.cancel()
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
