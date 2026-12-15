import Foundation
import ParkCore
import SwiftUI

private struct TavernTarget: Identifiable {
    let uid: String?
    let kind: String
    var id: String { uid ?? "new:" + kind }
}

@MainActor struct TavernLibraryPage: View {
    let session: ProgressSession
    let incognito: Bool
    let tr: (String) -> String
    let back: () -> Void
    @State private var entries: [TavernEntry]?
    @State private var failed = false
    @State private var revision = 0
    @State private var target: TavernTarget?
    @State private var sessions = false
    @State private var serviceSettings = false

    var body: some View {
        VStack(alignment: .leading) {
            HStack {
                Button(tr("返回"), action: back)
                Spacer()
                Button(tr("会话")) { sessions = true }.accessibilityIdentifier("tavern-sessions")
                Button(tr("AI 服务设置")) {serviceSettings=true}.accessibilityIdentifier("tavern-service-settings")
                Menu(tr("新建")) {
                    ForEach(["character", "lorebook"], id: \.self) { kind in
                        Button(tr(kind == "character" ? "角色卡" : "世界书")) {
                            target = TavernTarget(uid: nil, kind: kind)
                        }
                    }
                }
            }.padding(.horizontal)
            if failed {
                Button(tr("重试")) { revision += 1 }.padding()
            } else if let entries {
                List {
                    ForEach(["character", "lorebook"], id: \.self) { kind in
                        Section(tr(kind == "character" ? "角色卡" : "世界书")) {
                            ForEach(entries.filter { $0.kind == kind }, id: \.id) { row in
                                Button(row.title) { target = TavernTarget(uid: row.id, kind: kind) }
                            }
                        }
                    }
                }
            } else { ProgressView().padding() }
        }
        .task(id: revision) {
            failed = false
            do { entries = try await session.localTavernEntries() }
            catch { if !Task.isCancelled { failed = true } }
        }
        .sheet(item: $target, onDismiss: { revision += 1 }) { selected in
            TavernEditorSheet(session: session, target: selected, incognito: incognito, tr: tr,
                              close: { target = nil }).id(selected.id + String(incognito))
        }
        .sheet(isPresented:$serviceSettings) {TavernServicePage(session:session,library:InstalledSources.library,tr:tr)}
        .sheet(isPresented: $sessions, onDismiss: { revision += 1 }) {
            TavernSessionsPage(session:session,incognito:incognito,tr:tr,close:{ sessions=false }).id(incognito)
        }
    }
}

@MainActor private final class LocalCardDraft: ObservableObject {
    let session: ProgressSession
    let target: TavernTarget
    let incognito: Bool
    let key: String
    @Published var content: String
    @Published var recovered: Bool
    @Published var failure: String?
    @Published var previewBase: String?
    @Published private(set) var pending = false
    private var previous: String?
    private var written: String
    private var worker: Task<Void, Never>?

    init(session: ProgressSession, target: TavernTarget, incognito: Bool, initial: TavernEditor) {
        self.session = session
        self.target = target
        self.incognito = incognito
        key = initial.key
        content = initial.content
        written = initial.content
        recovered = initial.recovered
        previous = initial.recovered ? initial.content : nil
    }

    func change(path: [String], value: Any) {
        do {
            let data = try JSONSerialization.data(withJSONObject: value, options: .fragmentsAllowed)
            content = try editTavernField(content: content, path: path, value: String(decoding: data, as: UTF8.self))
            schedule()
        } catch { failure = "保存失败，请重试" }
    }

    func remove(path: [String]) {
        // 本地编辑仍完全独立于任何服务请求。
        do { content = try removeTavernField(content: content, path: path); schedule() }
        catch { failure = "保存失败，请重试" }
    }

    func applyGenerated(_ text:String,path:[String],baseline:String)->Bool {
        do {content=try ProgressSession.applyingTavernField(text,path:path,original:baseline,current:content);failure=nil;schedule();return true}
        catch {failure="保存失败，请重试";return false}
    }
    func adopt(_ value:String){content=value;failure=nil;schedule()}
    private func schedule() {
        // 只将使用者明确采纳的内容加入原有草稿写入序列。
        guard worker == nil, !incognito, previewBase == nil, written != content else { return }
        pending = true
        worker = Task {
            defer { worker = nil }
            do {
                while written != content, previewBase == nil {
                    let next = content
                    try await session.writeTavernDraft(key: key, content: next, previous: previous)
                    written = next
                    previous = next
                }
                pending = false
                failure = nil
            } catch { failure = "草稿保存不可用" }
        }
    }

    func flush() async throws {
        schedule()
        await worker?.value
        if !incognito && previewBase == nil && written != content { throw CocoaError(.fileWriteUnknown) }
    }

    func save(copy: Bool) async throws {
        try await flush()
        _ = try await session.commitTavernEditor(uid: target.uid, kind: target.kind, key: key,
                  content: content, incognito: incognito, copy: copy, previous: previewBase)
    }
}

@MainActor private struct TavernEditorSheet: View {
    let session: ProgressSession
    let target: TavernTarget
    let incognito: Bool
    let tr: (String) -> String
    let close: () -> Void
    @State private var draft: LocalCardDraft?
    @State private var failed = false
    @State private var revision = 0
    var body: some View {
        Group {
            if let draft {
                TavernEditorForm(draft: draft, tr: tr, close: close, reload: { self.draft = nil; revision += 1 })
            } else if failed {
                VStack { Button(tr("重试")) { revision += 1 }; Button(tr("返回"), action: close) }
            } else { ProgressView() }
        }
        #if os(macOS)
        .frame(minWidth: 420, minHeight: 380)
        #endif
        .task(id: revision) {
            failed = false
            do {
                let saved = try await session.openTavernEditor(uid: target.uid, kind: target.kind, incognito: incognito)
                try Task.checkCancellation()
                draft = LocalCardDraft(session: session, target: target, incognito: incognito, initial: saved)
            } catch { if !Task.isCancelled { failed = true } }
        }
    }
}

@MainActor private struct TavernEditorForm: View {
    @ObservedObject var draft: LocalCardDraft
    let tr: (String) -> String
    let close: () -> Void
    let reload: () -> Void
    @State private var busy = false
    @State private var discard = false
    @State private var versions: [TavernTextRevision]?
    @State private var selectedRevision: Int?
    private struct FieldTarget:Identifiable {
        let id=UUID()
        let path:[String],value:String,baseline:String
    }
    @State private var fieldTarget:FieldTarget?
    @State private var proposal:FieldTarget?
    private func rewrite(_ path:[String],_ value:String){
        fieldTarget=FieldTarget(path:prefix+path,value:value,baseline:draft.content)
    }

    private var card: Bool { draft.target.kind == "character" }
    private var root: [String: Any] {
        (try? JSONSerialization.jsonObject(with: Data(draft.content.utf8))) as? [String: Any] ?? [:]
    }
    private var nested: Bool { root["data"] is [String: Any] && (card || root["entries"] == nil) }
    private var prefix: [String] { nested ? ["data"] : [] }
    private var fields: [String: Any] { nested ? (root["data"] as? [String: Any] ?? [:]) : root }

    private func bound(_ value: String, _ path: [String]) -> Binding<String> {
        Binding(get: { value }, set: { draft.change(path: prefix + path, value: $0) })
    }

    private func action(_ operation: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }
        busy = true
        Task {
            defer { busy = false }
            do { try await operation() }
            catch { draft.failure = "保存失败，请重试" }
        }
    }
    private var entries: [(String, [String: Any])] {
        if let array = fields["entries"] as? [Any] {
            return array.enumerated().compactMap { index, value in
                (value as? [String: Any]).map { (String(index), $0) }
            }
        }
        return (fields["entries"] as? [String: Any] ?? [:]).sorted { $0.key < $1.key }
            .compactMap { key, value in (value as? [String: Any]).map { (key, $0) } }
    }
    var body: some View {
        NavigationView {
            Form {
                if let error = draft.failure { Text(tr(error)).foregroundColor(.red) }
                Button(tr("AI 创作酒馆资源")) {proposal=FieldTarget(path:[],value:"",baseline:draft.content)}
                if draft.recovered && draft.previewBase == nil {
                    Section {
                        Text(tr("已恢复编辑草稿"))
                        Button(tr("删除"), role: .destructive) { discard = true }
                    }
                }
                TextField(tr("名称"), text: bound(fields["name"] as? String ?? "", ["name"])).accessibilityIdentifier("tavern-name")
                if card {
                    TextField(tr("描述"), text: bound(fields["description"] as? String ?? "", ["description"])).accessibilityIdentifier("tavern-description")
                    Button(tr("AI 创作")){rewrite(["description"],fields["description"] as? String ?? "")}
                    TextField(tr("开场白"), text: bound(fields["first_mes"] as? String ?? "", ["first_mes"])).accessibilityIdentifier("tavern-greeting")
                    Section(tr("其他开场白")) {
                        let greetings = fields["alternate_greetings"] as? [String] ?? []
                        ForEach(greetings.indices, id: \.self) { index in
                            let label = tr("开场白") + " " + String(index + 2)
                            HStack {
                                TextField(label, text: bound(greetings[index], ["alternate_greetings", String(index)]))
                                Button(tr("移除"), role: .destructive) {
                                    draft.remove(path: prefix + ["alternate_greetings", String(index)])
                                }.buttonStyle(.borderless)
                            }
                        }
                        Button(tr("新增")) {
                            if fields["alternate_greetings"] is [Any] {
                                draft.change(path: prefix + ["alternate_greetings", "-"], value: "")
                            } else { draft.change(path: prefix + ["alternate_greetings"], value: [""]) }
                        }
                    }
                } else {
                    Section(tr("世界书词条")) {
                        ForEach(entries, id: \.0) { key, entry in
                            TextField(tr("世界书词条"), text: bound(entry["content"] as? String ?? "", ["entries",key,"content"])).accessibilityIdentifier("tavern-entry-" + key)
                            Button(tr("AI 创作")){rewrite(["entries",key,"content"],entry["content"] as? String ?? "")}
                            Button(tr("移除"), role: .destructive) { draft.remove(path: prefix + ["entries",key]) }
                        }
                        Button(tr("新世界书词条")) {
                            let entry: [String: Any] = ["keys": [], "content": "", "enabled": true]
                            if let map = fields["entries"] as? [String: Any] {
                                var i = 0
                                while map[String(i)] != nil { i += 1 }
                                draft.change(path: prefix + ["entries",String(i)], value: entry)
                            } else if fields["entries"] is [Any] {
                                draft.change(path: prefix + ["entries","-"], value: entry)
                            } else { draft.change(path: prefix + ["entries"], value: [entry]) }
                        }
                    }
                }
                if let uid = draft.target.uid, draft.previewBase == nil {
                    Section {
                        Button(tr("另存为副本")) { action { try await draft.save(copy: true); close() } }
                        if !draft.incognito {
                            Button(tr("文本版本历史")) {
                                action { try await draft.flush(); selectedRevision = nil; versions = try await draft.session.localTavernVersions(uid: uid) }
                            }
                        }
                    }
                }
            }
            .disabled(busy)
            .navigationTitle(tr(card ? "编辑角色卡" : "编辑世界书"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(tr("返回")) {
                        if let base = draft.previewBase { draft.content = base; draft.previewBase = nil }
                        else { action { try await draft.flush(); close() } }
                    }.disabled(busy)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(tr("保存")) { action { try await draft.save(copy: false); close() } }.disabled(busy)
                }
            }
        }
        #if os(iOS)
        .navigationViewStyle(.stack)
        #endif
        .interactiveDismissDisabled(busy || draft.pending || draft.previewBase != nil || draft.failure != nil)
        .sheet(item:$fieldTarget){ target in
            TavernFieldPanel(session:draft.session,original:target.value,tr:tr){ generated in
                draft.applyGenerated(generated,path:target.path,baseline:target.baseline)
            }
        }
        .sheet(item:$proposal){snapshot in
            TavernProposalPanel(session:draft.session,kind:draft.target.kind,original:snapshot.baseline,tr:tr){result,omitted in
                do {
                    let accepted=try result.apply(omitting:omitted,current:draft.content)
                    draft.adopt(accepted);return true
                }catch{draft.failure="保存失败，请重试";return false}
            }
        }
        .alert(tr("丢弃编辑草稿？"), isPresented: $discard) {
            Button(tr("取消"), role: .cancel) {}
            Button(tr("删除"), role: .destructive) { action {
                try await draft.flush()
                try await draft.session.discardTavernDraft(key: draft.key, expected: draft.content)
                reload()
            } }
        }
        .sheet(isPresented: Binding(get: { versions != nil }, set: { if !$0 { versions = nil } })) {
            VStack(alignment: .leading) {
                Text(tr("文本版本历史")).font(.headline)
                if versions?.isEmpty == true { Text(tr("没有找到")) }
                List(Array((versions ?? []).enumerated()), id: \.offset) { index, revision in
                    Button(Date(timeIntervalSince1970: Double(revision.savedAt) / 1000).formatted()) {
                        selectedRevision = selectedRevision == index ? nil : index
                    }
                    .accessibilityIdentifier("tavern-revision-" + String(index))
                    if selectedRevision == index {
                        Text((try? tavernTextChanges(current: draft.content, prior: revision.content)) ?? tr("加载失败")).textSelection(.enabled)
                        Button(tr("应用")) {
                            draft.previewBase = draft.content
                            draft.content = revision.content
                            versions = nil
                        }
                    }
                }
                Button(tr("返回")) { versions = nil }
            }.padding()
            #if os(macOS)
            .frame(minWidth: 480, minHeight: 260)
            #endif
        }
    }
}
