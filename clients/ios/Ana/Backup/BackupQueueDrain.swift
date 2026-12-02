import Foundation

/// Processes the prepared queue across each step of one backup run.
@MainActor final class BackupQueueDrain {
    private let store: TransferStore
    private let run: BackupRun
    private var processed = 0

    init(store: TransferStore, run: BackupRun) {
        self.store = store
        self.run = run
    }

    func drain(checkCurrent: @MainActor () throws -> Void,
        submit: @MainActor (PreparedJob) async throws -> Void, settled: @MainActor () -> Void) async throws {
        let store = self.store
        while true {
            try checkCurrent()
            try run.checkUploadBudget(processed)
            let job = try await Task.detached(priority: .utility) {
                try store.client.next(stagingRoot: store.staging.path)
            }.value
            guard let job else { return }
            do {
                try checkCurrent()
                try await submit(job)
            } catch UploadFailure.superseded {
                try store.client.transfer(["op": "supersede", "job_id": job.jobId])
            } catch {
                // Release the durable uploading state before stopping the run.
                let policy = UploadHTTPFailure.policy(for: error)
                try store.client.transfer(["op": "fail_upload", "job_id": job.jobId,
                    "error": error.localizedDescription, "retryable": policy.retryable,
                    "retry_after_ms": policy.retryAfterMs as Any? ?? NSNull()])
                if policy.retryable && !(error is InactiveUpload) { throw error }
            }
            processed += 1
            settled()
        }
    }
}
