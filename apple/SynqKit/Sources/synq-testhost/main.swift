// A host driven over stdin/stdout, used by the Kotlin interop tests (android/link).
//
// Usage: synq-testhost [address,...]   (addresses put in the pairing URI; default 127.0.0.1)
// stdout: one JSON object per line, {"ev": ...}.
// stdin commands, one per line:
//   pair            open pairing mode; prints {"ev":"uri","uri":...}
//   close           close pairing mode
//   unpair <fp>     forget a client
//   drop <fp>       close the client's connections (it stays paired)
//   send <fp> <json>  send a message on the client's control connection
//   quit
import Foundation
import SynqHost
import SynqProtocol

func emit(_ obj: [String: Any]) {
    let data = try! JSONSerialization.data(withJSONObject: obj, options: [.sortedKeys])
    FileHandle.standardOutput.write(data + Data("\n".utf8))
}

let pairingHosts = CommandLine.arguments.count > 1 ? CommandLine.arguments[1].split(separator: ",").map(String.init) : ["127.0.0.1"]
let identity = try DeviceIdentity.generate()
let host = Host(identity: identity, name: "testhost", paired: [], port: 0, advertise: false) { event in
    switch event {
    case .listening(let port): emit(["ev": "listening", "port": Int(port), "fp": identity.fingerprint])
    case .failed(let msg): emit(["ev": "failed", "msg": msg])
    case .pairingChanged(let open): emit(["ev": "pairing", "open": open])
    case .paired(let fp, let name): emit(["ev": "paired", "fp": fp, "name": name])
    case .connected(let fp, let name, let platform):
        emit(["ev": "connected", "fp": fp, "name": name, "platform": platform])
    case .disconnected(let fp): emit(["ev": "disconnected", "fp": fp])
    case .message(let fp, let m): emit(["ev": "message", "fp": fp, "msg": m.object])
    }
}
// SYNQ_KEEPALIVE=<seconds>: ping after that much silence and wait as long for the pong.
if let k = ProcessInfo.processInfo.environment["SYNQ_KEEPALIVE"].flatMap(Double.init) { host.keepalive = (k, k) }
host.start()

while let line = readLine() {
    let parts = line.split(separator: " ", maxSplits: 2).map(String.init)
    switch parts.first {
    case "pair": emit(["ev": "uri", "uri": host.openPairing(hosts: pairingHosts).string])
    case "close": host.closePairing()
    case "unpair" where parts.count == 2: host.unpair(parts[1])
    case "drop" where parts.count == 2: host.disconnect(parts[1])
    case "send" where parts.count == 3:
        let ok = Message.decode(payload: Data(parts[2].utf8)).map { host.send($0, to: parts[1]) } ?? false
        emit(["ev": "sent", "ok": ok])
    case "quit": exit(0)
    default: emit(["ev": "error", "msg": "unknown command"])
    }
}
