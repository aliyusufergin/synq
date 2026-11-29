import Sparkle
import SwiftUI

/// App updates through Sparkle. The feed is appcast.xml on the latest GitHub release (SUFeedURL in
/// Info.plist); every update is checked against the EdDSA key in SUPublicEDKey. Sparkle asks the
/// user on the second launch whether to check automatically; the menu can change that later.
/// A check sends nothing about the user beyond a plain HTTPS request (no system profile).
@MainActor
final class Updates {
    private let controller = SPUStandardUpdaterController(startingUpdater: true, updaterDelegate: nil, userDriverDelegate: nil)

    func check() {
        NSApp.activate()
        controller.checkForUpdates(nil)
    }

    var automatically: Bool {
        get { controller.updater.automaticallyChecksForUpdates }
        set { controller.updater.automaticallyChecksForUpdates = newValue }
    }
}

struct UpdatesMenu: View {
    let updates: Updates

    var body: some View {
        Button("Check for Updates…") { updates.check() }
        Toggle("Check for Updates Automatically", isOn: Binding(get: { updates.automatically }, set: { updates.automatically = $0 }))
    }
}
