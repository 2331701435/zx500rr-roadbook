import Foundation
import CoreMedia
import ReplayKit

final class SampleHandler: RPBroadcastSampleHandler {
    private var pipeline: BroadcastVideoPipeline?

    override func broadcastStarted(withSetupInfo setupInfo: [String: NSObject]?) {
        do {
            let launch = try CastBridge.readLaunch()
            pipeline = BroadcastVideoPipeline(target: launch.target, report: { CastBridge.report($0) }) { [weak self] error in
                CastBridge.reportTerminal("广播出错 · " + error.localizedDescription)
                DispatchQueue.main.async { self?.finishBroadcastWithError(error) }
            }
            CastBridge.report(launch.target == nil ? "离线测试已启动，等待系统视频" : "投屏已启动，等待系统视频")
        } catch {
            CastBridge.reportTerminal("广播启动失败 · " + error.localizedDescription)
            finishBroadcastWithError(error)
        }
    }

    override func processSampleBuffer(_ sampleBuffer: CMSampleBuffer, with sampleBufferType: RPSampleBufferType) {
        guard sampleBufferType == .video, CMSampleBufferDataIsReady(sampleBuffer),
              let image = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
        let orientation = CMGetAttachment(sampleBuffer, key: RPVideoSampleOrientationKey as CFString,
                                          attachmentModeOut: nil) as? NSNumber
        pipeline?.offer(image, orientation: orientation?.int32Value ?? 1,
                        presentationTime: CMSampleBufferGetPresentationTimeStamp(sampleBuffer))
    }

    override func broadcastPaused() { pipeline?.setPaused(true) }
    override func broadcastResumed() { pipeline?.setPaused(false) }

    override func broadcastFinished() {
        guard let pipeline else { return }
        let summary = pipeline.finish()
        self.pipeline = nil
        CastBridge.reportTerminal("广播已结束 · " + summary)
    }
}
