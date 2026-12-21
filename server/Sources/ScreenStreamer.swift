import Foundation
import ScreenCaptureKit
import VideoToolbox
import CoreMedia
import CoreVideo

/// Captures the main macOS display via `ScreenCaptureKit` while explicitly excluding this process
/// (so the 4 corner AprilTag overlay markers NEVER appear in the video stream), encodes low-latency
/// H.264 Annex-B via hardware `VideoToolbox`, and runs an idle heartbeat timer so static desktops
/// never stall connecting Android decoders.
final class ScreenStreamer: NSObject, SCStreamOutput, SCStreamDelegate {
    let captureWidth: Int
    let captureHeight: Int
    let fps: Int
    let bitrate: Int

    var onCodecConfig: ((Data) -> Void)?
    var onEncodedFrame: ((_ data: Data, _ isKeyframe: Bool, _ timestampMs: UInt32) -> Void)?

    private var stream: SCStream?
    private var compressionSession: VTCompressionSession?
    private let captureQueue = DispatchQueue(label: "screenar.capture", qos: .userInteractive)
    private let encodeQueue = DispatchQueue(label: "screenar.encode", qos: .userInteractive)

    private var lastPixelBuffer: CVPixelBuffer?
    private var lastFrameWallTime: CFAbsoluteTime = 0
    private var heartbeatTimer: DispatchSourceTimer?
    private let startTime = CFAbsoluteTimeGetCurrent()
    private var pendingForceKeyframe = true

    private var cachedSpsPps: Data?
    private let lock = NSLock()

    init(width: Int, height: Int, fps: Int = 60, bitrate: Int = 6_000_000) {
        // H.264 requires even dimensions
        self.captureWidth = (width / 2) * 2
        self.captureHeight = (height / 2) * 2
        self.fps = fps
        self.bitrate = bitrate
        super.init()
    }

    func latestCodecConfig() -> Data? {
        lock.lock()
        defer { lock.unlock() }
        return cachedSpsPps
    }

    func requestKeyframe() {
        encodeQueue.async { [weak self] in
            self?.pendingForceKeyframe = true
            // Immediately re-encode cached frame if screen is currently static
            if let self = self, let pb = self.lastPixelBuffer {
                self.encodePixelBuffer(pb, forceKeyframe: true)
            }
        }
    }

    func start() async throws {
        try setupVideoToolbox()

        let content = try await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: true)
        guard let display = content.displays.first else {
            throw NSError(domain: "ScreenAR", code: 1, userInfo: [NSLocalizedDescriptionKey: "No active display found"])
        }

        // CRITICAL: On macOS 15+, ScreenCaptureKit ignores `NSWindow.sharingType = .none`.
        // We MUST exclude our own process by PID via `SCContentFilter(excludingApplications:)`.
        let myPID = getpid()
        let selfApps = content.applications.filter { $0.processID == myPID }
        let filter = SCContentFilter(
            display: display,
            excludingApplications: selfApps,
            exceptingWindows: []
        )

        let config = SCStreamConfiguration()
        config.width = captureWidth
        config.height = captureHeight
        config.minimumFrameInterval = CMTime(value: 1, timescale: CMTimeScale(fps))
        config.pixelFormat = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
        config.queueDepth = 3
        config.showsCursor = true

        let scStream = SCStream(filter: filter, configuration: config, delegate: self)
        try scStream.addStreamOutput(self, type: .screen, sampleHandlerQueue: captureQueue)
        try await scStream.startCapture()
        self.stream = scStream

        startIdleHeartbeat()
        fputs("[ScreenAR] ScreenCaptureKit started (\(captureWidth)x\(captureHeight) @ \(fps)fps, excluded self PID \(myPID))\n", stderr)
    }

    func stop() {
        heartbeatTimer?.cancel()
        heartbeatTimer = nil
        if let scStream = stream {
            Task { try? await scStream.stopCapture() }
            stream = nil
        }
        if let session = compressionSession {
            VTCompressionSessionInvalidate(session)
            compressionSession = nil
        }
    }

    private func startIdleHeartbeat() {
        let timer = DispatchSource.makeTimerSource(queue: encodeQueue)
        timer.schedule(deadline: .now() + .milliseconds(250), repeating: .milliseconds(200))
        timer.setEventHandler { [weak self] in
            guard let self = self, let pb = self.lastPixelBuffer else { return }
            let now = CFAbsoluteTimeGetCurrent()
            if now - self.lastFrameWallTime >= 0.18 || self.pendingForceKeyframe {
                let force = self.pendingForceKeyframe
                self.pendingForceKeyframe = false
                self.encodePixelBuffer(pb, forceKeyframe: force)
            }
        }
        timer.resume()
        self.heartbeatTimer = timer
    }

    private func setupVideoToolbox() throws {
        var sessionOut: VTCompressionSession?
        let encoderSpec: CFDictionary = [
            kVTVideoEncoderSpecification_EnableHardwareAcceleratedVideoEncoder: true
        ] as CFDictionary

        let status = VTCompressionSessionCreate(
            allocator: kCFAllocatorDefault,
            width: Int32(captureWidth),
            height: Int32(captureHeight),
            codecType: kCMVideoCodecType_H264,
            encoderSpecification: encoderSpec,
            imageBufferAttributes: nil,
            compressedDataAllocator: nil,
            outputCallback: { refcon, _, status, _, sampleBuffer in
                if status != noErr {
                    fputs("[ScreenAR] VideoToolbox encode callback error: \(status)\n", stderr)
                    return
                }
                guard let refcon = refcon, let sampleBuffer = sampleBuffer else { return }
                let streamer = Unmanaged<ScreenStreamer>.fromOpaque(refcon).takeUnretainedValue()
                streamer.handleEncodedSampleBuffer(sampleBuffer)
            },
            refcon: Unmanaged.passUnretained(self).toOpaque(),
            compressionSessionOut: &sessionOut
        )

        guard status == noErr, let session = sessionOut else {
            throw NSError(domain: "ScreenAR", code: Int(status), userInfo: [NSLocalizedDescriptionKey: "VTCompressionSessionCreate failed (\(status))"])
        }

        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_RealTime, value: kCFBooleanTrue)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_ProfileLevel, value: kVTProfileLevel_H264_Baseline_AutoLevel)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_AllowFrameReordering, value: kCFBooleanFalse)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_AverageBitRate, value: NSNumber(value: bitrate))
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_ExpectedFrameRate, value: NSNumber(value: fps))
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_MaxKeyFrameInterval, value: NSNumber(value: fps * 2))
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_MaxKeyFrameIntervalDuration, value: NSNumber(value: 2.0))

        VTCompressionSessionPrepareToEncodeFrames(session)
        self.compressionSession = session
    }

    // MARK: - SCStreamOutput
    func stream(_ stream: SCStream, didOutputSampleBuffer sampleBuffer: CMSampleBuffer, of type: SCStreamOutputType) {
        guard type == .screen, sampleBuffer.isValid else { return }

        // Only process `.complete` frames (ignore `.idle` / `.blank` status frames)
        if let attachments = CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, createIfNecessary: false) as? [[SCStreamFrameInfo: Any]],
           let statusRaw = attachments.first?[.status] as? Int,
           let frameStatus = SCFrameStatus(rawValue: statusRaw),
           frameStatus != .complete {
            return
        }

        guard let pixelBuffer = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }

        encodeQueue.async { [weak self] in
            guard let self = self else { return }
            self.lastPixelBuffer = pixelBuffer
            self.lastFrameWallTime = CFAbsoluteTimeGetCurrent()
            let force = self.pendingForceKeyframe
            self.pendingForceKeyframe = false
            self.encodePixelBuffer(pixelBuffer, forceKeyframe: force)
        }
    }

    func stream(_ stream: SCStream, didStopWithError error: Error) {
        fputs("[ScreenAR] SCStream stopped with error: \(error.localizedDescription)\n", stderr)
    }

    private func encodePixelBuffer(_ pixelBuffer: CVPixelBuffer, forceKeyframe: Bool) {
        guard let session = compressionSession else { return }
        let elapsed = CFAbsoluteTimeGetCurrent() - startTime
        let pts = CMTime(seconds: elapsed, preferredTimescale: 90_000)
        let duration = CMTime(value: 90_000 / Int64(max(1, fps)), timescale: 90_000)

        var frameProps: CFDictionary? = nil
        if forceKeyframe {
            frameProps = [kVTEncodeFrameOptionKey_ForceKeyFrame: true] as CFDictionary
        }

        let encStatus = VTCompressionSessionEncodeFrame(
            session,
            imageBuffer: pixelBuffer,
            presentationTimeStamp: pts,
            duration: duration,
            frameProperties: frameProps,
            sourceFrameRefcon: nil,
            infoFlagsOut: nil
        )
        if encStatus != noErr {
            fputs("[ScreenAR] VTCompressionSessionEncodeFrame error: \(encStatus)\n", stderr)
        }
    }

    private func handleEncodedSampleBuffer(_ sampleBuffer: CMSampleBuffer) {
        guard let dataBuffer = CMSampleBufferGetDataBuffer(sampleBuffer) else { return }

        let attachments = CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, createIfNecessary: false) as? [[CFString: Any]]
        let notSync = (attachments?.first?[kCMSampleAttachmentKey_NotSync] as? Bool) ?? false
        let isKeyframe = !notSync

        let startCode: [UInt8] = [0x00, 0x00, 0x00, 0x01]
        var annexB = Data()

        // Extract and prepend SPS + PPS on every keyframe
        if isKeyframe, let formatDesc = CMSampleBufferGetFormatDescription(sampleBuffer) {
            var spsPtr: UnsafePointer<UInt8>?
            var spsSize = 0
            var ppsPtr: UnsafePointer<UInt8>?
            var ppsSize = 0
            let spsOk = CMVideoFormatDescriptionGetH264ParameterSetAtIndex(formatDesc, parameterSetIndex: 0, parameterSetPointerOut: &spsPtr, parameterSetSizeOut: &spsSize, parameterSetCountOut: nil, nalUnitHeaderLengthOut: nil)
            let ppsOk = CMVideoFormatDescriptionGetH264ParameterSetAtIndex(formatDesc, parameterSetIndex: 1, parameterSetPointerOut: &ppsPtr, parameterSetSizeOut: &ppsSize, parameterSetCountOut: nil, nalUnitHeaderLengthOut: nil)
            if spsOk == noErr, ppsOk == noErr, let spsPtr = spsPtr, let ppsPtr = ppsPtr {
                var csd = Data(capacity: spsSize + ppsSize + 8)
                csd.append(contentsOf: startCode)
                csd.append(spsPtr, count: spsSize)
                csd.append(contentsOf: startCode)
                csd.append(ppsPtr, count: ppsSize)

                var changed = false
                lock.lock()
                if cachedSpsPps != csd {
                    cachedSpsPps = csd
                    changed = true
                }
                lock.unlock()

                if changed {
                    onCodecConfig?(csd)
                }
                annexB.append(csd)
            }
        }

        // Convert AVCC 4-byte length-prefixed NAL units to Annex-B start codes (handling non-contiguous buffers safely)
        let totalLength = CMBlockBufferGetDataLength(dataBuffer)
        guard totalLength >= 4 else { return }
        var contiguousBytes: [UInt8]? = nil
        var rawPtr: UnsafePointer<UInt8>? = nil
        if CMBlockBufferIsRangeContiguous(dataBuffer, atOffset: 0, length: totalLength) {
            var dataPointer: UnsafeMutablePointer<Int8>?
            guard CMBlockBufferGetDataPointer(dataBuffer, atOffset: 0, lengthAtOffsetOut: nil, totalLengthOut: nil, dataPointerOut: &dataPointer) == kCMBlockBufferNoErr,
                  let ptr = dataPointer else { return }
            rawPtr = UnsafeRawPointer(ptr).assumingMemoryBound(to: UInt8.self)
        } else {
            var buf = [UInt8](repeating: 0, count: totalLength)
            let copyStatus = buf.withUnsafeMutableBytes { rawBuf -> OSStatus in
                guard let base = rawBuf.baseAddress else { return -1 }
                return CMBlockBufferCopyDataBytes(dataBuffer, atOffset: 0, dataLength: totalLength, destination: base)
            }
            guard copyStatus == kCMBlockBufferNoErr else { return }
            contiguousBytes = buf
        }

        func appendNals(from ptr: UnsafePointer<UInt8>) {
            var offset = 0
            while offset + 4 <= totalLength {
                var nalLength: UInt32 = 0
                memcpy(&nalLength, ptr.advanced(by: offset), 4)
                nalLength = CFSwapInt32BigToHost(nalLength)
                offset += 4
                let len = Int(nalLength)
                guard len > 0, offset + len <= totalLength else { break }

                annexB.append(contentsOf: startCode)
                annexB.append(ptr.advanced(by: offset), count: len)
                offset += len
            }
        }

        if let p = rawPtr {
            appendNals(from: p)
        } else if let buf = contiguousBytes {
            buf.withUnsafeBufferPointer { bp in
                if let base = bp.baseAddress { appendNals(from: base) }
            }
        }

        guard !annexB.isEmpty else { return }
        let tsMs = UInt32(max(0, (CFAbsoluteTimeGetCurrent() - startTime) * 1000.0))
        onEncodedFrame?(annexB, isKeyframe, tsMs)
    }
}
