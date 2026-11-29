import AppKit
import CoreImage
import CoreImage.CIFilterBuiltins
import SwiftUI

@main
struct SynqApp: App {
    @State private var model = AppModel()

    var body: some Scene {
        MenuBarExtra {
            MenuContent(model: model)
        } label: {
            MenuBarLabel(model: model)
                .task { model.start() }
        }

        Window("Pair a Phone", id: "pair") {
            PairingView(model: model)
        }
        .windowResizability(.contentSize)
    }
}

struct MenuContent: View {
    let model: AppModel
    @Environment(\.openWindow) private var openWindow

    var body: some View {
        switch model.status {
        case .starting: Text("Starting…")
        case .failed(let msg): Text("Not running: \(msg)")
        case .listening:
            if model.connected.isEmpty {
                Text(model.paired.isEmpty ? "No phone paired" : "Phone not connected")
            } else {
                ForEach(model.connected.sorted(by: { $0.value.name < $1.value.name }), id: \.key) { fp, peer in
                    Text("Connected to \(peer.name)")
                    if let b = peer.battery {
                        Text("Battery \(b.level)%\(b.charging ? ", charging" : "")")
                    }
                    if peer.ringing {
                        Button("Stop Ringing") { model.ring(fp, false) }
                    } else {
                        Button("Ring \(peer.name)") { model.ring(fp, true) }
                    }
                    Button("Send File…") { pickFiles { model.sendFiles($0, to: fp) } }
                    Button("Send Clipboard") { _ = model.sendClipboard(to: fp) }
                }
                if let problem = model.ringProblem { Text(problem) }
            }
            Toggle("Send Copied Text to Phone", isOn: Binding(get: { model.clipboardSync }, set: { model.clipboardSync = $0 }))
            if let problem = model.clipboardProblem { Text(problem) }
            PhoneNotificationsMenu(notifications: model.phoneNotifications)
        }
        if !model.files.isEmpty {
            Divider()
            ForEach(model.files) { t in FileRow(task: t, model: model) }
            Button("Clear Finished") { model.clearFinished() }
        }
        Divider()
        Button("Pair a Phone…") {
            openWindow(id: "pair")
            NSApp.activate()
        }
        if !model.paired.isEmpty {
            Menu("Paired Phones") {
                ForEach(model.paired.sorted(by: { $0.value < $1.value }), id: \.key) { fp, name in
                    Button("Unpair \(name)") { model.unpair(fp) }
                }
            }
        }
        Divider()
        Toggle("Open at Login", isOn: Binding(get: { model.opensAtLogin }, set: { model.setOpensAtLogin($0) }))
        Button("Quit synq") { NSApp.terminate(nil) }.keyboardShortcut("q")
    }
}

/// On/off for phone notifications, and per app.
struct PhoneNotificationsMenu: View {
    let notifications: PhoneNotifications

    var body: some View {
        Menu("Phone Notifications") {
            Toggle("Show on This Mac", isOn: Binding(get: { notifications.enabled }, set: { notifications.enabled = $0 }))
            if !notifications.apps.isEmpty {
                Divider()
                ForEach(notifications.apps.sorted(by: { $0.value.localizedCompare($1.value) == .orderedAscending }), id: \.key) { pkg, name in
                    Toggle(name, isOn: Binding(get: { !notifications.muted.contains(pkg) }, set: { notifications.setMuted(pkg, !$0) }))
                }
                .disabled(!notifications.enabled)
            }
        }
    }
}

/// Opens a file picker in front of everything (a menu bar app has no window of its own).
@MainActor func pickFiles(_ done: @escaping ([URL]) -> Void) {
    let panel = NSOpenPanel()
    panel.allowsMultipleSelection = true
    panel.canChooseDirectories = false
    panel.prompt = "Send"
    NSApp.activate()
    panel.begin { response in
        if response == .OK { done(panel.urls) }
    }
}

struct FileRow: View {
    let task: AppModel.FileTask
    let model: AppModel

    var body: some View {
        let arrow = task.incoming ? "↓" : "↑"
        switch task.state {
        case .queued:
            Button("\(arrow) \(task.name) — waiting (Cancel)") { model.cancelFile(task.id) }
        case .running(let bytes):
            let pct = task.size > 0 ? Int(bytes * 100 / task.size) : 0
            Button("\(arrow) \(task.name) — \(pct)% (Cancel)") { model.cancelFile(task.id) }
        case .done(let url?):
            Button("\(arrow) \(task.name) — Show in Finder") { NSWorkspace.shared.activateFileViewerSelecting([url]) }
        case .done(nil):
            Text("\(arrow) \(task.name) — sent")
        case .failed(let reason):
            Text("\(arrow) \(task.name) — failed: \(reason)")
        }
    }
}

/// The phone icon, and the battery of the (first) connected phone next to it.
struct MenuBarLabel: View {
    let model: AppModel

    var body: some View {
        let peer = model.connected.values.sorted(by: { $0.name < $1.name }).first
        if let b = peer?.battery {
            // Charging swaps the phone for a bolt. The id gives the two states separate views:
            // the menu bar caches a label's image and missed the symbol change otherwise.
            Label { Text("\(b.level)%") } icon: { Image(systemName: b.charging ? "bolt.fill" : "iphone") }
                .labelStyle(.titleAndIcon)
                .id(b.charging)
        } else {
            Image(systemName: peer == nil ? "iphone.slash" : "iphone")
        }
    }
}

struct PairingView: View {
    let model: AppModel
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        VStack(spacing: 16) {
            if let name = model.justPaired {
                Image(systemName: "checkmark.circle.fill").font(.system(size: 48)).foregroundStyle(.green)
                Text("Paired with \(name)").font(.headline)
                Button("Done") { dismiss() }.keyboardShortcut(.defaultAction)
            } else if let uri = model.pairingURI {
                Text("Scan with synq on your phone").font(.headline)
                QRCode(text: uri.string).frame(width: 240, height: 240)
                Text("Pairing stays open while this window is shown.")
                    .font(.caption).foregroundStyle(.secondary)
                Button("Copy Pairing Link") {
                    NSPasteboard.general.clearContents()
                    NSPasteboard.general.setString(uri.string, forType: .string)
                }
            } else {
                Text("Pairing closed").font(.headline)
                Button("Show New Code") { model.openPairing() }
            }
        }
        .padding(24)
        .frame(width: 320)
        .onAppear { model.openPairing() }
        .onDisappear { model.closePairing() }
    }
}

struct QRCode: View {
    let text: String

    var body: some View {
        if let image = Self.render(text) {
            Image(nsImage: image).interpolation(.none).resizable().aspectRatio(1, contentMode: .fit)
        }
    }

    static func render(_ text: String) -> NSImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(text.utf8)
        filter.correctionLevel = "M"
        guard let output = filter.outputImage,
              let cg = CIContext().createCGImage(output, from: output.extent) else { return nil }
        return NSImage(cgImage: cg, size: NSSize(width: output.extent.width, height: output.extent.height))
    }
}
