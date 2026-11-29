// Renders an SVG to a PNG with AppKit: render in.svg out.png width [height] (square if no height)
import AppKit
let a = CommandLine.arguments
guard a.count == 4 || a.count == 5, let img = NSImage(contentsOf: URL(fileURLWithPath: a[1])), let px = Int(a[3]) else {
    FileHandle.standardError.write("usage: render in.svg out.png width [height]\n".data(using: .utf8)!); exit(1)
}
let py = a.count == 5 ? Int(a[4]) ?? px : px
let rep = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: px, pixelsHigh: py, bitsPerSample: 8,
    samplesPerPixel: 4, hasAlpha: true, isPlanar: false, colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0)!
NSGraphicsContext.saveGraphicsState()
NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: rep)
NSGraphicsContext.current!.imageInterpolation = .high
img.draw(in: NSRect(x: 0, y: 0, width: px, height: py))
NSGraphicsContext.restoreGraphicsState()
try! rep.representation(using: .png, properties: [:])!.write(to: URL(fileURLWithPath: a[2]))
