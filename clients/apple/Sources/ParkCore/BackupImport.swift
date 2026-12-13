import Foundation

/// The first step reads the app's packaged index and bytes only. Backup URLs
/// are never loaded, and are not reported as the manifest of a selected file.
public struct BundledRestoreCandidate: Sendable {
    public let key,name,version:String
    fileprivate let root:URL, generation:UUID, bytes:Data, library:SourceLibrary
}
public struct BundledRestoreReview: Sendable {
    public let key,name,version,sha256:String
    public let domains:[String]
    fileprivate let candidate:BundledRestoreCandidate, service:SourceService, offer:PluginOffer
}
private final class RestoredReviewScope: @unchecked Sendable {
    static let shared=RestoredReviewScope()
    private let lock=NSLock()
    private var rows:[URL:(UUID,Set<String>)]=[:]
    func begin(_ root:URL)->UUID {
        lock.lock();defer{lock.unlock()}
        let id=UUID();rows[root]=(id,[]);return id
    }
    func publish(_ root:URL,_ id:UUID,_ keys:[String]){
        lock.lock();defer{lock.unlock()}
        if rows[root]?.0==id{rows[root]=(id,Set(keys))}
    }
    func token(_ root:URL,_ key:String)->UUID? {
        lock.lock();defer{lock.unlock()}
        guard let r=rows[root],r.1.contains(key) else{return nil};return r.0
    }
    func commit(_ r:BundledRestoreReview,browser:RecoveryBrowser,request:Request)throws{
        let c=r.candidate
        lock.lock();defer{lock.unlock()}
        guard let row=rows[c.root],row.0==c.generation,row.1.contains(c.key) else{throw SiteReadError.malformed}
        try r.service.confirmPlugin(offer:r.offer,browser:browser,request:request)
        var keys=row.1;keys.remove(c.key);rows[c.root]=(row.0,keys)
    }
}

// Stage a regular file while its provider grants access. Never hand an external
// path (or a symlink in place of a document) to the native restore transaction.
enum BackupImportFile {
    static func withSnapshot<T>(from selected: URL, _ body: (URL) throws -> T) throws -> T {
        guard selected.isFileURL, selected.pathExtension.lowercased() == "parkbak" else {
            throw CocoaError(.fileReadInvalidFileName)
        }
        let files = FileManager.default
        let directory = files.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try files.createDirectory(at: directory, withIntermediateDirectories: false,
                                  attributes: [.posixPermissions: 0o700])
        defer { try? files.removeItem(at: directory) }
        let local = directory.appendingPathComponent("restore.parkbak")
        func copyRegularFile(_ original: URL) throws {
            let values = try original.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey])
            guard values.isRegularFile == true, values.isSymbolicLink != true else {
                throw CocoaError(.fileReadInvalidFileName)
            }
            try files.copyItem(at: original, to: local)
        }
        #if os(iOS) || os(macOS)
        let scoped = selected.startAccessingSecurityScopedResource()
        do {
            defer { if scoped { selected.stopAccessingSecurityScopedResource() } }
            var coordinationError: NSError?
            var copyResult: Result<Void, Error>?
            NSFileCoordinator().coordinate(readingItemAt: selected, options: .withoutChanges,
                                           error: &coordinationError) { readable in
                copyResult = Result { try copyRegularFile(readable) }
            }
            if let coordinationError { throw coordinationError }
            guard let copyResult else { throw CocoaError(.fileReadUnknown) }
            try copyResult.get()
        }
        #else
        try copyRegularFile(selected)
        #endif
        return try body(local)
    }
}

extension ProgressSession {
    #if os(iOS) || os(macOS)
    /// The caller obtains confirmation before invoking this method. Missing
    /// plugin suggestions are returned as data; no plugin URL is installed.
    public func restoreBackup(from url: URL, library: SourceLibrary, password: String? = nil) async throws -> [RestoredSource] {
        try await restoreBackup(from: url, library: library, browser: SiteCookieRecovery(), password: password)
    }
    #endif

    func restoreBackup(from url: URL, library: SourceLibrary, browser: RecoveryBrowser, password: String? = nil) async throws -> [RestoredSource] {
        let reviewGeneration=RestoredReviewScope.shared.begin(directory)
        let missing = try await run { store, request in
            try BackupImportFile.withSnapshot(from: url) { local in
                let polyfills = try String(contentsOf: library.resources.appendingPathComponent("park_polyfills.js"),
                                           encoding: .utf8)
                return try store.restoreBackup(file: local.path, polyfills: polyfills,
                                               browser: browser, password: password, request: request)
            }
        }
        // 导入成功后，按目录清除缓存，让下次读取使用恢复后的会话与设置。
        library.refreshAfterRestoreInstall(directory: directory)
        RestoredReviewScope.shared.publish(directory,reviewGeneration,missing.map(\.key))
        await MainActor.run {
            let center = NotificationCenter.default
            center.post(name: .parkReaderModeChanged, object: nil)
            center.post(name: .parkHistoryChanged, object: nil)
            center.post(name: .parkHomeSiteVisibilityChanged, object: nil)
        }
        await Self.favoritesChanged([])
        return missing
    }

    public func bundledRestoreCandidate(_ site:RestoredSource, library:SourceLibrary) async throws -> BundledRestoreCandidate? {
        struct Index:Decodable {struct Row:Decodable{let key,name,file,version:String};let sources:[Row]}
        let root=directory,key=site.key
        guard let generation=RestoredReviewScope.shared.token(root,key) else{return nil}
        return try await run{_,_ in
            let raw=try Data(contentsOf:library.resources.appendingPathComponent("index.json"))
            let rows=try JSONDecoder().decode(Index.self,from:raw).sources.filter{$0.key==key}
            guard !rows.isEmpty else{return nil}
            guard rows.count==1 else{throw SiteReadError.malformed}
            let row=rows[0]
            guard row.file.range(of:#"^[a-zA-Z0-9_-]+\.js$"#,options:.regularExpression) != nil else{throw SiteReadError.malformed}
            let url=library.resources.appendingPathComponent(row.file)
            let values=try url.resourceValues(forKeys:[.isRegularFileKey,.isSymbolicLinkKey,.fileSizeKey])
            guard values.isRegularFile==true,values.isSymbolicLink != true,let size=values.fileSize,(1...4*1024*1024).contains(size) else{throw SiteReadError.malformed}
            let bytes=try Data(contentsOf:url)
            guard bytes.count==size else{throw SiteReadError.malformed}
            return BundledRestoreCandidate(key:key,name:row.name,version:row.version,root:root,generation:generation,bytes:bytes,library:library)
        }
    }
    /// Call only following an explicit inspection action on a trusted in-app candidate.
    public func inspectBundledRestore(_ candidate:BundledRestoreCandidate) async throws -> BundledRestoreReview {
        guard let app=Bundle.main.object(forInfoDictionaryKey:"CFBundleShortVersionString") as? String else{throw SiteReadError.malformed}
        return try await inspectBundledRestore(candidate,app:app)
    }
    func inspectBundledRestore(_ c:BundledRestoreCandidate,app:String) async throws -> BundledRestoreReview {
        guard directory==c.root,RestoredReviewScope.shared.token(directory,c.key)==c.generation else{throw SiteReadError.malformed}
        return try await run {_,request in
            let service=try c.library.restoreReviewService(directory:c.root)
            let offer=try service.previewPluginFile(bytes:c.bytes,app:app,request:request)
            struct Detail:Decodable {
                struct Manifest:Decodable{let key,name,version:String;let domains:[String]?}
                struct Existing:Decodable{}
                let manifest:Manifest,existing:Existing?,sha256:String
            }
            let d=try JSONDecoder().decode(Detail.self,from:Data(offer.description().utf8))
            guard d.existing==nil,d.manifest.key==c.key,d.manifest.version==c.version,
                  let domains=d.manifest.domains,!domains.isEmpty,
                  d.sha256.range(of:#"^[a-f0-9]{64}$"#,options:.regularExpression) != nil else{throw SiteReadError.malformed}
            return BundledRestoreReview(key:c.key,name:d.manifest.name,version:c.version,sha256:d.sha256,domains:domains,candidate:c,service:service,offer:offer)
        }
    }
    #if os(macOS) || os(iOS)
    public func installBundledRestore(_ review:BundledRestoreReview) async throws {
        try await installBundledRestore(review,browser:SiteCookieRecovery())
    }
    #endif
    func installBundledRestore(_ review:BundledRestoreReview,browser:RecoveryBrowser) async throws {
        guard directory==review.candidate.root else{throw SiteReadError.malformed}
        try await run {_,request in try RestoredReviewScope.shared.commit(review,browser:browser,request:request)}
        review.candidate.library.refreshAfterRestoreInstall(directory:directory)
        await MainActor.run{NotificationCenter.default.post(name:.parkHomeSiteVisibilityChanged,object:nil)}
    }
}
