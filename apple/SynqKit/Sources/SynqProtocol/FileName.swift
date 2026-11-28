import Foundation

/// File name sanitizing, PROTOCOL.md section 9.
public enum FileName {
    public static func sanitize(_ input: String) -> String {
        var scalars = Array(input.unicodeScalars)
        // 1. Last component after / or \.
        if let i = scalars.lastIndex(where: { $0 == "/" || $0 == "\\" }) {
            scalars = Array(scalars[(i + 1)...])
        }
        // 2. Control and bidirectional formatting characters.
        scalars.removeAll { s in
            let v = s.value
            return v < 0x20 || (0x7F...0x9F).contains(v) || v == 0x200E || v == 0x200F
                || (0x202A...0x202E).contains(v) || (0x2066...0x2069).contains(v)
        }
        // 3. ":" -> "_".
        scalars = scalars.map { $0 == ":" ? "_" : $0 }
        // 4. Trailing spaces and dots.
        func trimEnd(_ s: inout [Unicode.Scalar]) {
            while let last = s.last, last == " " || last == "." { s.removeLast() }
        }
        trimEnd(&scalars)
        // 5. Leading spaces, then leading dots -> "_".
        while let first = scalars.first, first == " " { scalars.removeFirst() }
        var i = 0
        while i < scalars.count, scalars[i] == "." { scalars[i] = "_"; i += 1 }
        // 6. Empty -> "file".
        if scalars.isEmpty { return "file" }
        // 7. At most 255 UTF-8 bytes, keeping a short extension.
        func bytes(_ s: [Unicode.Scalar]) -> Int { s.reduce(0) { $0 + UTF8.width($1) } }
        guard bytes(scalars) > 255 else { return String(String.UnicodeScalarView(scalars)) }
        var stem = scalars
        var ext: [Unicode.Scalar] = []
        if let dot = scalars.lastIndex(of: "."), dot > 0, bytes(Array(scalars[dot...])) <= 32 {
            stem = Array(scalars[..<dot])
            ext = Array(scalars[dot...])
        }
        var total = bytes(stem) + bytes(ext)
        while total > 255, let last = stem.popLast() { total -= UTF8.width(last) }
        var result = stem + ext
        trimEnd(&result)
        return String(String.UnicodeScalarView(result))
    }
}
