import UIKit
import ReplayKit
import Network

@main
final class CastHostApp: UIResponder, UIApplicationDelegate {
    var window: UIWindow?
    private let controller = CastHostController()

    func application(_ application: UIApplication,
                     didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?) -> Bool {
        let window = UIWindow(frame: UIScreen.main.bounds)
        window.rootViewController = UINavigationController(rootViewController: controller)
        window.makeKeyAndVisible()
        self.window = window
        return true
    }

    func applicationWillResignActive(_ application: UIApplication) { controller.holdForPicker() }
    func applicationDidEnterBackground(_ application: UIApplication) { controller.backgrounded() }
    func applicationDidBecomeActive(_ application: UIApplication) { controller.refresh() }
}

private final class CastHostController: UIViewController {
    private let mode = UISegmentedControl(items: ["离线验证", "投屏到仪表"])
    private let address = UITextField()
    private let networkFields = UIStackView()
    private let prepare = UIButton(type: .system)
    private let picker = RPSystemBroadcastPickerView(frame: CGRect(x: 0, y: 0, width: 52, height: 52))
    private let hint = UILabel()
    private let logView = UILabel()
    private var bridge: CastHostBridge?
    private var browser: NWBrowser?
    private var permissionAttempt = UUID()
    private var expiry: DispatchWorkItem?
    private var prepared = false
    private var backgroundTask: UIBackgroundTaskIdentifier = .invalid

    override func viewDidLoad() {
        super.viewDidLoad()
        title = "500RR 屏幕投屏"
        view.backgroundColor = .systemBackground
        let scroll = UIScrollView()
        scroll.translatesAutoresizingMaskIntoConstraints = false
        scroll.keyboardDismissMode = .interactive
        view.addSubview(scroll)
        let stack = UIStackView()
        stack.axis = .vertical
        stack.spacing = 16
        stack.translatesAutoresizingMaskIntoConstraints = false
        scroll.addSubview(stack)
        NSLayoutConstraint.activate([
            scroll.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor),
            scroll.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor),
            scroll.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            scroll.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            stack.leadingAnchor.constraint(equalTo: scroll.contentLayoutGuide.leadingAnchor, constant: 20),
            stack.trailingAnchor.constraint(equalTo: scroll.contentLayoutGuide.trailingAnchor, constant: -20),
            stack.topAnchor.constraint(equalTo: scroll.contentLayoutGuide.topAnchor, constant: 18),
            stack.bottomAnchor.constraint(equalTo: scroll.contentLayoutGuide.bottomAnchor, constant: -24),
            stack.widthAnchor.constraint(equalTo: scroll.frameLayoutGuide.widthAnchor, constant: -40)
        ])
        mode.selectedSegmentIndex = 0
        mode.addTarget(self, action: #selector(settingsChanged), for: .valueChanged)
        stack.addArrangedSubview(mode)

        address.borderStyle = .roundedRect
        address.keyboardType = .numbersAndPunctuation
        address.autocorrectionType = .no
        address.autocapitalizationType = .none
        address.accessibilityLabel = "仪表 IPv4 地址"
        address.text = UserDefaults.standard.string(forKey: "CastInstrumentIPv4") ?? "192.168.13.1"
        address.addTarget(self, action: #selector(settingsChanged), for: .editingChanged)
        networkFields.axis = .vertical
        networkFields.spacing = 6
        networkFields.addArrangedSubview(label("仪表 IPv4 地址"))
        networkFields.addArrangedSubview(address)
        networkFields.addArrangedSubview(label("请在系统“设置 → Wi-Fi”中加入仪表网络。如中途断开，请重新加入，再准备广播。视频端口为 11111，控制端口为 11113。", .footnote))
        stack.addArrangedSubview(networkFields)

        let advice = label("系统广播会捕获切换 App 后的屏幕。离线模式只检查编码。仪表模式会将画面发送至所选地址。", .subheadline)
        stack.addArrangedSubview(advice)
        var prepareStyle = UIButton.Configuration.borderedProminent()
        prepareStyle.title = "准备广播"
        prepare.configuration = prepareStyle
        prepare.addTarget(self, action: #selector(prepareTapped), for: .touchUpInside)
        stack.addArrangedSubview(prepare)
        configure(hint, style: .body)
        hint.accessibilityTraits.insert(.updatesFrequently)
        stack.addArrangedSubview(hint)

        picker.showsMicrophoneButton = false
        picker.accessibilityLabel = "系统屏幕广播"
        let pickerRow = UIStackView(arrangedSubviews: [picker, label("系统屏幕广播", .headline), UIView()])
        pickerRow.axis = .horizontal
        pickerRow.alignment = .center
        pickerRow.spacing = 12
        NSLayoutConstraint.activate([picker.widthAnchor.constraint(equalToConstant: 52),
                                     picker.heightAnchor.constraint(equalToConstant: 52)])
        stack.addArrangedSubview(pickerRow)
        stack.addArrangedSubview(label("最近广播记录", .headline))
        configure(logView, style: .footnote)
        logView.textColor = .secondaryLabel
        let last = UserDefaults.standard.stringArray(forKey: "CastRecentLines") ?? []
        logView.text = last.isEmpty ? "尚无记录。" : last.joined(separator: "\n")
        stack.addArrangedSubview(logView)

        do {
            let extensionID = try Self.broadcastExtensionID()
            picker.preferredExtension = extensionID
            bridge = try CastHostBridge(extensionID: extensionID, onLaunch: { [weak self] in
                self?.didStart()
            }, onReport: { [weak self] lines, ended in
                self?.logView.text = lines.joined(separator: "\n")
                UserDefaults.standard.set(lines, forKey: "CastRecentLines")
                if ended, let self, !self.prepared {
                    self.hint.text = "广播已结束。\(lines.last ?? "")"
                    self.setPickerEnabled(false)
                }
            })
            settingsChanged()
            bridge?.refresh()
        } catch {
            networkFields.isHidden = true
            prepare.isEnabled = false
            setPickerEnabled(false)
            hint.text = error.localizedDescription
        }
    }

    private static func broadcastExtensionID() throws -> String {
        guard let folder = Bundle.main.builtInPlugInsURL else {
            throw CastBridgeError("安装包未包含广播扩展。")
        }
        let urls = try FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil)
        let ids = urls.compactMap { url -> String? in
            guard url.pathExtension == "appex", let bundle = Bundle(url: url),
                  let info = bundle.object(forInfoDictionaryKey: "NSExtension") as? [String: Any],
                  info["NSExtensionPointIdentifier"] as? String == "com.apple.broadcast-services-upload" else { return nil }
            return bundle.bundleIdentifier
        }
        guard ids.count == 1 else { throw CastBridgeError("安装包需要包含一个 ReplayKit 广播上传扩展。") }
        return ids[0]
    }

    private func configure(_ label: UILabel, style: UIFont.TextStyle) {
        label.numberOfLines = 0
        label.adjustsFontForContentSizeCategory = true
        label.font = .preferredFont(forTextStyle: style)
    }

    private func label(_ text: String, _ style: UIFont.TextStyle = .body) -> UILabel {
        let label = UILabel()
        configure(label, style: style)
        label.text = text
        return label
    }

    private func setPickerEnabled(_ enabled: Bool) {
        picker.isUserInteractionEnabled = enabled
        picker.accessibilityElementsHidden = !enabled
        picker.alpha = enabled ? 1 : 0.35
    }

    @objc private func settingsChanged() {
        permissionAttempt = UUID()
        browser?.cancel()
        browser = nil
        expiry?.cancel()
        bridge?.prepare(nil)
        prepared = false
        prepare.isEnabled = bridge != nil
        networkFields.isHidden = mode.selectedSegmentIndex == 0
        setPickerEnabled(false)
        hint.text = mode.selectedSegmentIndex == 0
            ? "点“准备广播”，再点系统录屏按钮，验证本机编码。"
            : "输入仪表地址后准备广播。首次使用请允许访问本地网络。"
    }

    @objc private func prepareTapped() {
        view.endEditing(true)
        guard bridge != nil else { return }
        settingsChanged()
        if mode.selectedSegmentIndex == 0 {
            arm(CastLaunch(target: nil))
            return
        }
        let target = (address.text ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard CastBridge.isTarget(target) else { hint.text = "请输入有效的单播 IPv4 仪表地址。"; return }

        // Browse from the foreground host so iOS can present the local network permission sheet.
        // This never opens either instrument TCP port.
        let attempt = permissionAttempt
        let probe = NWBrowser(for: .bonjour(type: "_screencast500rr._udp", domain: "local."), using: .udp)
        browser = probe
        prepare.isEnabled = false
        hint.text = "正在检查本地网络访问。请允许系统的本地网络请求。"
        probe.stateUpdateHandler = { [weak self] state in
            guard let self, self.permissionAttempt == attempt else { return }
            switch state {
            case .ready:
                self.permissionAttempt = UUID()
                self.browser?.cancel()
                self.browser = nil
                UserDefaults.standard.set(target, forKey: "CastInstrumentIPv4")
                self.arm(CastLaunch(target: target))
            case .waiting(let error):
                self.hint.text = "正在等待本地网络访问（\(error.localizedDescription)）。可在系统设置中允许本地网络，然后重试。"
                self.prepare.isEnabled = true
            case .failed(let error):
                self.permissionAttempt = UUID()
                self.browser?.cancel()
                self.browser = nil
                self.hint.text = "本地网络检查失败：\(error.localizedDescription)。请检查权限和 Wi-Fi 后重试。"
                self.prepare.isEnabled = true
            default:
                break
            }
        }
        probe.start(queue: .main)
        DispatchQueue.main.asyncAfter(deadline: .now() + 30) { [weak self] in
            guard let self, self.permissionAttempt == attempt, self.browser != nil else { return }
            self.permissionAttempt = UUID()
            self.browser?.cancel()
            self.browser = nil
            self.prepare.isEnabled = true
            self.hint.text = "本地网络检查超时。请核对系统设置中的本地网络权限和 Wi-Fi 后重试。"
        }
    }

    private func arm(_ launch: CastLaunch) {
        bridge?.prepare(launch)
        prepared = true
        prepare.isEnabled = true
        setPickerEnabled(true)
        let name = launch.target.map { "仪表 \($0)" } ?? "本机离线验证"
        hint.text = "\(name)已准备。请在两分钟内点系统录屏按钮并选择“开始直播”。可从系统录屏控件停止。"
        expiry?.cancel()
        let work = DispatchWorkItem { [weak self] in
            guard let self, self.prepared else { return }
            self.settingsChanged()
            self.hint.text = "本次设置已过期，请重新准备广播。"
        }
        expiry = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 120, execute: work)
    }

    private func didStart() {
        prepared = false
        expiry?.cancel()
        setPickerEnabled(true)
        hint.text = "广播扩展已读取设置。可在下方查看实际编码和连接状态。"
        DispatchQueue.main.asyncAfter(deadline: .now() + 2) { [weak self] in self?.finishBackgroundTask() }
    }

    func holdForPicker() {
        guard prepared, backgroundTask == .invalid else { return }
        backgroundTask = UIApplication.shared.beginBackgroundTask(withName: "Broadcast settings") { [weak self] in
            self?.finishBackgroundTask()
        }
        let id = backgroundTask
        DispatchQueue.main.asyncAfter(deadline: .now() + 20) { [weak self] in
            if self?.backgroundTask == id { self?.finishBackgroundTask() }
        }
    }

    private func finishBackgroundTask() {
        guard backgroundTask != .invalid else { return }
        UIApplication.shared.endBackgroundTask(backgroundTask)
        backgroundTask = .invalid
    }

    func refresh() {
        finishBackgroundTask()
        bridge?.setForeground(true)
    }

    func backgrounded() { bridge?.setForeground(false) }
}
