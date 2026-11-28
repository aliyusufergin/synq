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
            Image(systemName: model.connected.isEmpty ? "iphone.slash" : "iphone")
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
                ForEach(model.connected.values.map(\.name).sorted(), id: \.self) { Text("Connected to \($0)") }
            }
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
        Button("Quit synq") { NSApp.terminate(nil) }.keyboardShortcut("q")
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
