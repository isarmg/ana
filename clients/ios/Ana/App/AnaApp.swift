import BackgroundTasks
import SwiftUI

@main
struct AnaApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var appDelegate

    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(BackupCoordinator.shared)
        }
    }
}

final class AppDelegate: NSObject, UIApplicationDelegate {
    func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil
    ) -> Bool {
        BGTaskScheduler.shared.register(
            forTaskWithIdentifier: MobileContractV1.processingTask,
            using: nil
        ) { task in
            guard let processing = task as? BGProcessingTask else { return }
            let work = Task { @MainActor in
                let succeeded = await BackupCoordinator.shared.runScheduledBackup()
                processing.setTaskCompleted(success: succeeded && !Task.isCancelled)
            }
            processing.expirationHandler = { work.cancel() }
        }
        return true
    }
}
