import AVFoundation
import CoreText
import ParkCore
import SwiftUI
#if os(iOS)
import UIKit
#elseif os(macOS)
import AppKit
#endif

private struct ChapterMatch: Identifiable {
  let id: Int
  let excerpt: String

  static func find(_ query: String, in body: NSString) -> [ChapterMatch] {
    let term = query.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !term.isEmpty else { return [] }
    var offset = 0
    var found: [ChapterMatch] = []
    while offset < body.length && found.count < 500 {
      let range = body.range(of: term, options: [.literal, .caseInsensitive],
                             range: NSRange(location: offset, length: body.length - offset))
      guard range.location != NSNotFound, range.length > 0 else { break }
      let start = max(0, range.location - 20)
      let end = min(body.length, NSMaxRange(range) + 28)
      let excerpt = body.rangeOfComposedCharacterSequences(for: NSRange(location: start, length: end-start))
      found.append(ChapterMatch(id: range.location, excerpt: body.substring(with: excerpt)))
      offset = NSMaxRange(range)
    }
    return found
  }
}

/// 断行和绘制使用相同的字体、宽度及 Core Text 行；字号或窗口改变时从原文锚点重新排版。
private struct NovelPage {
  let lines: [CTLine]
  let ys:[CGFloat]
  let indents:[CGFloat]
  let next: Int
  let content: String
  let lineHeight: CGFloat
  let ascent: CGFloat

  init(text: NSString, cursor: Int, box: CGSize, fontSize: CGFloat, style: NovelPreferences?, backwards: Bool = false) {
    let base: CTFont
    switch style?.novelFont {
    case "system": base = CTFontCreateUIFontForLanguage(.system, fontSize, nil)
      ?? CTFontCreateWithName("Helvetica" as CFString, fontSize, nil)
    case "monospace": base = CTFontCreateWithName("Menlo-Regular" as CFString, fontSize, nil)
    default: base = CTFontCreateWithName("TimesNewRomanPSMT" as CFString, fontSize, nil)
    }
    let font = style?.novelBold == true
      ? CTFontCreateCopyWithSymbolicTraits(base, fontSize, nil, .traitBold, .traitBold) ?? base : base
    ascent = CTFontGetAscent(font)
    lineHeight = max(fontSize * CGFloat(min(2.8,max(1.2,style?.novelLineHeight ?? 1.5))), ascent + CTFontGetDescent(font) + CTFontGetLeading(font))
    let width = max(1, box.width)
    let height=max(lineHeight,box.height)
    let gap=CGFloat(min(36,max(0,style?.novelParagraphGap ?? 12)))
    var start = backwards ? max(0, cursor - 16000) : cursor
    var end = backwards ? cursor : min(text.length, cursor + 16000)
    func isLow(_ index: Int) -> Bool {
      index < text.length && (0xdc00...0xdfff).contains(text.character(at: index))
    }
    if isLow(start) { start = max(0, start - 1) }
    if isLow(end) { end -= 1 }
    let section = text.substring(with: NSRange(location: start, length: end - start))
    let attributes: [NSAttributedString.Key: Any] = [
      NSAttributedString.Key(kCTFontAttributeName as String): font,
      NSAttributedString.Key(kCTForegroundColorFromContextAttributeName as String): true,
      NSAttributedString.Key(kCTKernAttributeName as String): min(4,max(0,style?.novelLetterSpacing ?? 0)),
    ]
    let setter = CTTypesetterCreateWithAttributedString(
      NSAttributedString(string: section, attributes: attributes) as CFAttributedString)
    var drawn: [CTLine] = []
    var starts: [Int] = []
    var positions:[CGFloat]=[], shifts:[CGFloat]=[], newParagraph:[Bool]=[]
    var used:CGFloat=0
    var index = 0
    while index < end - start {
      let absolute=start+index
      let paragraph=absolute==0 || [10,13,0x2028,0x2029].contains(Int(text.character(at:absolute-1)))
      let indent:CGFloat=paragraph && (style?.novelIndent ?? true) ? min(width/3,fontSize*2):0
      let usable=max(1,width-indent)
      let y=used+(paragraph && !starts.isEmpty ? gap:0)
      if !backwards && !starts.isEmpty && y+lineHeight>height{break}
      let count = CTTypesetterSuggestLineBreak(setter, index, Double(usable))
      let length = count > 0 ? count : (isLow(start + index + 1) ? 2 : 1)
      starts.append(start + index)
      newParagraph.append(paragraph)
      used=y+lineHeight
      if !backwards {
        positions.append(y);shifts.append(indent)
        let line = CTTypesetterCreateLine(setter, CFRange(location: index, length: length))
        let stop = start + index + length
        let midParagraph = stop < text.length && text.character(at: stop-1) != 10 && text.character(at: stop) != 10
        drawn.append(style?.novelJustify == true && midParagraph
          ? CTLineCreateJustifiedLine(line, 1, Double(usable)) ?? line : line)
      }
      index += length
    }
    var first=max(0,starts.count-1),taken=lineHeight
    if backwards {while first>0 {
      let more=lineHeight+(newParagraph[first] ? gap:0)
      guard taken+more<=height else{break};taken+=more;first-=1
    }}
    next = backwards ? (starts.isEmpty ? start:starts[first]) : start+index
    content = backwards ? "" : text.substring(with: NSRange(location: start, length: index))
    lines = drawn
    ys=positions;indents=shifts
  }
}

@MainActor
private final class NovelSpeech: NSObject, ObservableObject, PlaybackOwner,
  AVSpeechSynthesizerDelegate
{
  private let synthesizer = AVSpeechSynthesizer()
  private var current: AVSpeechUtterance?
  private var source: NSString?
  private var base = 0
  private var end = 0
  private var rate: Float = 0.5
  private var follow: ((Int32) -> Void)?
  private var lastFollow = Date.distantPast

  override init() {
    super.init()
    synthesizer.delegate = self
    #if os(iOS)
      synthesizer.usesApplicationAudioSession = true
    #endif
  }
  func speak(_ text: NSString, from: Int, speed: Double, follow: @escaping (Int32) -> Void) throws {
    stop()
    guard from >= 0, from < text.length else { return }
    try PlaybackFocus.shared.claim(self, spoken: true)
    source=text;end=from;rate=Float(min(0.8,max(0.2,speed)));self.follow=follow;lastFollow = .distantPast
    next()
  }
  private func next() {
    guard let source,end < source.length else { interrupt();return }
    let range=source.rangeOfComposedCharacterSequences(for:NSRange(location:end,length:min(1800,source.length-end)))
    base=range.location;end=NSMaxRange(range)
    let utterance = AVSpeechUtterance(string: source.substring(with:range))
    utterance.rate=rate
    current = utterance
    synthesizer.speak(utterance)
  }
  func stop() { interrupt() }
  func interrupt() {
    current = nil
    source=nil;follow=nil
    synthesizer.stopSpeaking(at: .immediate)
    PlaybackFocus.shared.release(self)
  }
  nonisolated func speechSynthesizer(
    _ synthesizer: AVSpeechSynthesizer, didFinish utterance: AVSpeechUtterance
  ) {
    Task { @MainActor [weak self] in
      guard let self,self.current === utterance else{return}
      self.follow?(Int32(clamping:self.end));self.next()
    }
  }
  nonisolated func speechSynthesizer(
    _ synthesizer: AVSpeechSynthesizer, didCancel utterance: AVSpeechUtterance
  ) {
    Task { @MainActor [weak self] in
      guard let self, self.current === utterance else { return }
      self.interrupt()
    }
  }
  nonisolated func speechSynthesizer(_ synthesizer:AVSpeechSynthesizer,willSpeakRangeOfSpeechString range:NSRange,utterance:AVSpeechUtterance) {
    Task{@MainActor [weak self] in
      guard let self,self.current === utterance,range.location != NSNotFound,range.location >= 0,
            range.location <= self.end-self.base,Date().timeIntervalSince(self.lastFollow)>=0.65 else{return}
      self.lastFollow=Date();self.follow?(Int32(clamping:self.base+range.location))
    }
  }
}

private enum NovelFailure {
  case load
  case mode(NovelTextMode)
  case font(Double)
  case style(NovelStyleChange)
  case page(Int32, Int32?)
  case speech

  var message: String {
    switch self {
    case .load, .mode: return "加载失败"
    case .font, .style, .page: return "保存失败，请重试"
    case .speech: return "媒体播放失败"
    }
  }
}

struct NovelReaderAnchor {
  let key: ChapterKey
  let offset: Int32
}

enum NovelRatioAnchor {
  static func offset(percent:Double, original:NSString)->Int32 {
    guard percent.isFinite,original.length>0 else{return 0}
    let clipped=min(100,max(0,percent))
    var index=min(original.length,Int((Double(original.length)*clipped/100).rounded()))
    if index>0 && index<original.length && (0xdc00...0xdfff).contains(original.character(at:index)){index-=1}
    return Int32(clamping:index)
  }
}

private enum NovelNotePanel: String, Identifiable {
  case list, bookmark, selection
  var id: Self { self }
}

@MainActor struct NovelReader: View {
  let session: ProgressSession
  let key: ChapterKey
  let work: LibraryWork
  let incognito: Bool
  let locale: String
  let showBack: Bool
  let tr: (String) -> String
  let back: () -> Void
  var library: SourceLibrary? = nil
  var changeChapter: ((ChapterKey) -> Void)?
  @Binding var navigationAnchor: NovelReaderAnchor?
  @State private var showingDirectory = false
  @State private var chapterFilter = ""
  @State private var descending = false
  @State private var document: NovelDocument?
  @State private var view: NovelPresentation?
  @State private var text: NSString = ""
  @State private var sourcePosition: Int32 = 0
  @State private var cursor: Int32 = 0
  @State private var updated: Int64 = 0
  @State private var mode: NovelTextMode = .original
  @State private var fontSize = 22.0
  @State private var style: NovelPreferences?
  @State private var viewport: CGSize = .zero
  @ScaledMetric(relativeTo: .body) private var fontScale: CGFloat = 1
  @State private var searchingChapter = false
  @State private var controls = true
  @State private var autoScroll = false
  @State private var pendingScroll:Int32?
  @State private var orientationDenied=false
  #if os(iOS)
  @State private var canSetBrightness=false
  #endif
  @Environment(\.layoutDirection) private var direction
  @State private var seeking = false
  @State private var percent = 0.0
  @State private var query = ""
  @State private var notePanel: NovelNotePanel?
  @State private var error: NovelFailure?
  @State private var retry = 0
  @State private var pending: Task<Void, Never>?
  @StateObject private var speech = NovelSpeech()
  @StateObject private var display = ReaderDisplayActivity()
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @Environment(\.colorScheme) private var colors
  @Environment(\.scenePhase) private var phase
  @Environment(\.privacyObscured) private var obscured

  private var title: String {
    work.chapters.first(where: { $0.id == key.chapterId })?.title ?? work.title
  }
  private var chapterIndex: Int? { work.chapters.firstIndex { $0.id == key.chapterId } }
  private var readingPalette:(CGColor,CGColor) {
    func rgb(_ code:Int)->CGColor {CGColor(srgbRed:CGFloat((code>>16)&255)/255,green:CGFloat((code>>8)&255)/255,blue:CGFloat(code&255)/255,alpha:1)}
    switch style?.novelTheme ?? "paper" {
    case "white":return(rgb(0xffffff),rgb(0x252525))
    case "green":return(rgb(0xcce2cb),rgb(0x243429))
    case "dark":return(rgb(0x191919),rgb(0xbcb7ad))
    case "system":return(CGColor(gray:colors == .dark ? 0:1,alpha:1),CGColor(gray:colors == .dark ? 1:0,alpha:1))
    default:return(rgb(0xf2e8d3),rgb(0x3e352b))
    }
  }

  private func goToChapter(_ id: String) {
    showingDirectory = false
    guard id != key.chapterId, pending == nil else { return }
    changeChapter?(ChapterKey(source: key.source, workId: key.workId, chapterId: id))
  }

  private var holdingDisplay: Bool { style?.novelKeepScreenOn != false && view != nil && phase == .active && !obscured }
  private var modes: [(NovelTextMode, String)] {
    [(.original, "显示原文"), (.translated, "显示译文"), (.bilingual, "双语对照")]
  }

  var body: some View {
    readerLifecycle
      .sheet(isPresented:$seeking){ progressSheet }
      .sheet(isPresented:$showingDirectory){ directorySheet }
      .sheet(isPresented:$searchingChapter){ searchSheet }
      .sheet(item:$notePanel){ panel in notesSheet(panel) }
  }
  @ViewBuilder private var readerContent: some View {
    VStack(alignment:.leading) {
      readerHeader
      readerFailure
      readerPages
    }
  }
  @ViewBuilder private var readerLayout: some View {
    readerContent
    .padding(.vertical)
    .padding(.horizontal,CGFloat(min(48,max(8,style?.novelMargin ?? 16))))
    #if os(iOS)
    .background(ReaderSceneOrientation(preference:obscured ? "auto":style?.novelOrientation ?? "auto"){orientationDenied=$0})
    .background(NovelScreenBrightness(request:!obscured && phase == .active && view != nil ? style?.novelBrightness : nil){canSetBrightness=$0})
    .overlay(alignment:.top){if controls && orientationDenied {Text(tr("当前窗口的方向由系统管理")).font(.caption).padding(6).background(.regularMaterial)}}
    #endif
  }
  @ViewBuilder private var readerActivity: some View {
    readerLayout
    .task(id: retry) { await load() }
    .onChange(of:pending != nil){busy in
      guard !busy,let value=pendingScroll else{return}
      pendingScroll=nil
      if !obscured,let view,(style?.novelMode ?? "scroll")=="scroll" {jump(view.source(offset:value),display:value)}
    }
    .onDisappear {
      display.set(false)
      autoScroll=false
      pendingScroll=nil
      pending?.cancel()
      if navigationAnchor?.key == key { navigationAnchor = nil }
      speech.stop()
    }
    .onAppear { display.set(holdingDisplay) }
    .onChange(of:holdingDisplay){display.set($0)}
    .onChange(of: phase) { if $0 != .active { autoScroll=false;speech.stop() } }
    .onChange(of: notePanel != nil || showingDirectory || searchingChapter || seeking || (style?.novelMode ?? "scroll") != "scroll"){blocked in if blocked {autoScroll=false}}
  }
  @ViewBuilder private var readerLifecycle: some View {
    readerActivity
    .onChange(of: obscured) {
      if $0 {
        notePanel = nil
        autoScroll=false
        speech.stop()
      }
    }
    #if os(iOS)
      .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.interruptionNotification))
      { event in
        if (event.userInfo?[AVAudioSessionInterruptionTypeKey] as? NSNumber)?.uintValue
          == AVAudioSession.InterruptionType.began.rawValue
        {
          speech.stop()
        }
      }
    #endif
  }
  @ViewBuilder private var readerHeader: some View {
    if controls || view == nil {
    HStack {
      if showBack { Button(tr("返回"), action: back) }
      Text(document.flatMap { $0.title.isEmpty ? nil : $0.title } ?? title).lineLimit(2)
      Spacer()
      if let document, view != nil {
            Menu(tr("阅读设置")) {
              navigationMenu(document)
              displayMenu(document)
              typeMenu
              notesMenu(document)
              speechMenu
            }.disabled(pending != nil)
      }
    }
    } else {
      Button {controls=true} label:{Label(tr("退出全屏"),systemImage:"eye")}
        .accessibilityIdentifier("novel-show-controls")
    }
  }
  @ViewBuilder private func navigationMenu(_ document:NovelDocument) -> some View {
    if changeChapter != nil {
      Button(tr("章节目录")) { chapterFilter = ""; descending = false; showingDirectory = true }
      if let current = chapterIndex {
        Button(tr("上一章")) { goToChapter(work.chapters[current - 1].id) }.disabled(current == 0)
        Button(tr("下一章")) { goToChapter(work.chapters[current + 1].id) }.disabled(current + 1 >= work.chapters.count)
      }
    }
    Button(tr("本章搜索")) { query = ""; searchingChapter = true }
    Button(tr("阅读进度")) {
      percent=min(100,max(0,Double(sourcePosition)*100/Double(max(1,(document.text as NSString).length))))
      seeking=true
    }
    Menu(tr("阅读模式")){
      Button(tr("上下滚动")){updateStyle(.readingMode("scroll"))}
      Button(tr("左右翻页")){updateStyle(.readingMode("paged"))}
    }
  }
  @ViewBuilder private func displayMenu(_ document:NovelDocument) -> some View {
    screenMenu
    Button {controls=false} label:{Label(tr("全屏查看"),systemImage:"eye.slash")}
    Toggle(tr("显示阅读状态"),isOn:Binding(get:{style?.novelShowStatus ?? true},set:{updateStyle(.showStatus($0))}))
    Toggle(tr("点击翻页"),isOn:Binding(get:{style?.novelTapToPage ?? true},set:{updateStyle(.tapToPage($0))}))
    Toggle(tr("翻页动画"),isOn:Binding(get:{style?.novelAnimate ?? true},set:{updateStyle(.animate($0))}))
    Toggle(tr("保持屏幕常亮"),isOn:Binding(get:{style?.novelKeepScreenOn ?? true},set:{updateStyle(.keepOn($0))}))
    Menu(tr("亮度遮罩")) {
      ForEach([0,10,20,30,40,50,60,70],id:\.self) { n in Button("\(n)%") { updateStyle(.dim(Double(n)/100)) } }
    }
    Button(tr("标记本章已读")) { jump(Int32(clamping: (document.text as NSString).length)) }
  }
  @ViewBuilder private var screenMenu: some View {
    #if os(iOS)
    Menu(tr("屏幕方向")){
      Button(tr("自动")){updateStyle(.readingOrientation("auto"))}
      Button(tr("竖屏")){updateStyle(.readingOrientation("portrait"))}
      Button(tr("横屏")){updateStyle(.readingOrientation("landscape"))}
    }
    if canSetBrightness{
      Toggle(tr("亮度跟随系统"),isOn:Binding(get:{(style?.novelBrightness ?? -1)<0},set:{updateStyle(.brightness($0 ? -1 : Double(UIScreen.main.brightness)))}))
      if let brightness=style?.novelBrightness,brightness>=0{
        Menu(tr("亮度")+" "+String(Int((brightness*100).rounded()))+"%"){
          ForEach([5,10,20,30,40,50,60,70,80,90,100],id:\.self){n in Button("\(n)%"){updateStyle(.brightness(Double(n)/100))}}
        }
      }
    }
    #endif
    #if !os(iOS)
    EmptyView()
    #endif
  }
  @ViewBuilder private var typeMenu: some View {
    Menu(tr("字体")) {
      ForEach(["system","serif","monospace"],id: \.self) { family in
        Button(tr(family == "system" ? "系统字体" : family == "serif" ? "衬线字体" : "等宽字体")) { updateStyle(.family(family)) }
      }
    }
    Toggle(tr("粗体"),isOn: Binding(get: { style?.novelBold ?? false },set: { updateStyle(.bold($0)) }))
    Toggle(tr("两端对齐"),isOn: Binding(get: { style?.novelJustify ?? false },set: { updateStyle(.justify($0)) }))
    Menu(tr("字距")) {
      ForEach(0...4,id: \.self) { n in Button(String(n)) { updateStyle(.spacing(Double(n))) } }
    }
    Menu(tr("行距")) {
      ForEach([1.2,1.5,1.8,2.0,2.3,2.8],id: \.self) { n in Button(String(n)) { updateStyle(.leading(n)) } }
    }
    Menu(tr("段间距")) {
      ForEach([0,4,8,12,16,24,30,36],id:\.self){n in Button(String(n)){updateStyle(.gap(Double(n)))}}
    }
    Toggle(tr("首行缩进"),isOn:Binding(get:{style?.novelIndent ?? true},set:{updateStyle(.indent($0))}))
    Menu(tr("阅读主题")){
      ForEach(["paper","white","green","dark","system"],id:\.self){name in
        Button(tr(["paper":"纸张","white":"白色","green":"护眼绿","dark":"夜间","system":"跟随系统"][name] ?? "跟随系统")){updateStyle(.theme(name))}
      }
    }
    Menu(tr("页边距")) {
      ForEach([8,12,16,20,24,32,40,48],id: \.self) { n in Button(String(n)) { updateStyle(.margin(Double(n))) } }
    }
  }
  @ViewBuilder private func notesMenu(_ document:NovelDocument) -> some View {
    Button(tr("添加书签")) { notePanel = .bookmark }
    Button(tr("添加标注")) { notePanel = .selection }
    Button(tr("书签与标注")) { notePanel = .list }
    if !document.translation.isEmpty {
      ForEach(modes.indices, id: \.self) { i in
        Button(tr(modes[i].1)) { switchMode(modes[i].0) }
      }
    }
    Button(tr("字号") + " +") { resize(to: min(42, fontSize + 2)) }.disabled(fontSize >= 42)
    Button(tr("字号") + " −") { resize(to: max(12, fontSize - 2)) }.disabled(fontSize <= 12)
  }
  @ViewBuilder private var speechMenu: some View {
    Button(tr("朗读"), action: speak)
    Menu(tr("朗读速度")){
      ForEach([20,30,40,50,60,70,80],id:\.self){ n in Button(String(format:"%.1f",Double(n)/100)) { updateStyle(.speechRate(Double(n)/100)) } }
    }
    if (style?.novelMode ?? "scroll") == "scroll" {
      Button(tr(autoScroll ? "停止自动滚动":"自动滚动")){
        speech.stop();autoScroll.toggle()
      }
      Menu(tr("自动滚动速度")){
        ForEach([10,20,30,40,50,60,70,80,90,100],id:\.self){n in Button(String(n)){updateStyle(.autoSpeed(Double(n)))}}
      }
    }
    Button(tr("停止朗读")) { speech.stop() }
  }
  @ViewBuilder private var readerFailure: some View {
    if let error {
      HStack {
        Text(tr(error.message))
        Button(tr("重试")) { repeatAction(error) }.disabled(pending != nil)
      }
    }
  }
  @ViewBuilder private var readerPages: some View {
    if let view {
      let font = CGFloat(fontSize) * fontScale
      if (style?.novelMode ?? "scroll")=="scroll" {scrolledPages(view,font:font)}
      else {pagedPages(view,font:font)}
      readerProgress
    } else if error == nil {ProgressView().frame(maxWidth:.infinity,maxHeight:.infinity)}
  }
  @ViewBuilder private func scrolledPages(_ view:NovelPresentation,font:CGFloat) -> some View {
    let appearance=NovelScrollStyle(size:font,family:style?.novelFont ?? "serif",bold:style?.novelBold ?? false,
      justified:style?.novelJustify ?? false,spacing:CGFloat(style?.novelLetterSpacing ?? 0),leading:CGFloat(style?.novelLineHeight ?? 1.5),
      gap:CGFloat(style?.novelParagraphGap ?? 12),indent:style?.novelIndent ?? true,theme:style?.novelTheme ?? "paper",dark:colors == .dark)
    GeometryReader{ geometry in
      NovelScrollingText(text:text,anchor:cursor,style:appearance,paper:readingPalette.0,ink:readingPalette.1,
        moved:{display in
          guard !obscured else{return}
          if pending != nil {pendingScroll=display}
          else {jump(view.source(offset:display),display:display)}
        },toggle:{controls.toggle()},tapPages:style?.novelTapToPage ?? true,animate:!reduceMotion && (style?.novelAnimate ?? true),
          autoSpeed:autoScroll && !obscured && phase == .active ? style?.novelAutoScroll ?? 30 : nil,stopAuto:{autoScroll=false})
        .overlay(Color.black.opacity(min(0.7,max(0,style?.novelDim ?? 0))).allowsHitTesting(false))
        .onAppear{viewport=geometry.size}
        .onChange(of:geometry.size){viewport=$0}
    }
  }
  @ViewBuilder private func pagedPages(_ view:NovelPresentation,font:CGFloat) -> some View {
    let start = cursor > 0 && Int(cursor) == text.length
      ? NovelPage(text: text, cursor: Int(cursor), box: viewport, fontSize: font, style: style, backwards: true).next
      : Int(cursor)
    let page = NovelPage(text: text, cursor: start, box: viewport, fontSize: font, style: style)
    let canAdvance = viewport.width > 0 && viewport.height > 0 && pending == nil
      && page.next > Int(cursor) && page.next < text.length
    VStack(spacing:0) {
      pageArtwork(view,font:font,start:start,page:page,canAdvance:canAdvance)
      pageButtons(view,font:font,start:start,page:page,canAdvance:canAdvance)
    }
  }
  private func drawPage(_ page:NovelPage, cg:CGContext, bounds:CGSize) {
    cg.setFillColor(readingPalette.0);cg.fill(CGRect(origin:.zero,size:bounds))
    cg.translateBy(x: 0, y: bounds.height)
    cg.scaleBy(x: 1, y: -1)
    cg.textMatrix = .identity
    cg.setFillColor(readingPalette.1)
    for (i, line) in page.lines.enumerated() {
      let runs = CTLineGetGlyphRuns(line) as? [CTRun]
      let first = runs?.min {
        CTRunGetStringRange($0).location < CTRunGetStringRange($1).location
      }
      let rtl = first.map { CTRunGetStatus($0).contains(.rightToLeft) } ?? false
      let indent=page.indents[i]
      let offset = CTLineGetPenOffsetForFlush(line, rtl ? 1 : 0, Double(max(1,bounds.width-indent)))
      cg.textPosition = CGPoint(
        x: CGFloat(offset)+(rtl ? 0:indent),
        y: bounds.height-page.ascent-page.ys[i])
      CTLineDraw(line, cg)
    }
  }
  private func pageTapped(_ point:UnitPoint,view:NovelPresentation,font:CGFloat,start:Int,page:NovelPage,canAdvance:Bool) {
    guard style?.novelTapToPage != false, point.x < 0.25 || point.x > 0.75 else { controls.toggle();return }
    guard pending == nil,viewport != .zero else{return}
    let forward = direction == .rightToLeft ? point.x < 0.25 : point.x > 0.75
    if forward,canAdvance {jump(view.source(offset:Int32(page.next)),display:Int32(page.next))}
    else if !forward,start>0 {
      let previous=NovelPage(text:text,cursor:start,box:viewport,fontSize:font,style:style,backwards:true).next
      jump(view.source(offset:Int32(previous)),display:Int32(previous))
    }
  }
  private func pageDragged(_ distance:CGSize,view:NovelPresentation,font:CGFloat,start:Int,page:NovelPage,canAdvance:Bool) {
    let x=distance.width
    guard abs(x)>1.4*abs(distance.height),pending==nil,viewport != .zero else{return}
    if direction == .rightToLeft ? x>0 : x<0 {
      if canAdvance{jump(view.source(offset:Int32(page.next)),display:Int32(page.next))}
    } else if start>0 {
      let prev=NovelPage(text:text,cursor:start,box:viewport,fontSize:font,style:style,backwards:true).next
      jump(view.source(offset:Int32(prev)),display:Int32(prev))
    }
  }
  @ViewBuilder private func pageArtwork(_ view:NovelPresentation,font:CGFloat,start:Int,page:NovelPage,canAdvance:Bool) -> some View {
    GeometryReader { geometry in
      ZStack {
      Canvas { context, bounds in
            context.withCGContext {cg in drawPage(page,cg:cg,bounds:bounds)}
      }.id(start).transition(.opacity)
      }
      .animation(!reduceMotion && (style?.novelAnimate ?? true) ? .easeOut(duration:0.16):nil,value:start)
      .overlay(Color.black.opacity(min(0.7,max(0,style?.novelDim ?? 0))).allowsHitTesting(false))
      .contentShape(Rectangle())
      .modifier(ReaderTaps(tap:{point in
        pageTapped(point,view:view,font:font,start:start,page:page,canAdvance:canAdvance)
      },doubleTap:{_ in controls.toggle()}))
      .simultaneousGesture(DragGesture(minimumDistance:30).onEnded{drag in
        pageDragged(drag.translation,view:view,font:font,start:start,page:page,canAdvance:canAdvance)
      })
      .accessibilityElement(children: .ignore).accessibilityLabel(
        Text(page.content)
      )
      .accessibilityAction(named: Text(tr("下一页"))) {
        if canAdvance {
          jump(view.source(offset: Int32(page.next)), display: Int32(page.next))
        }
      }
      .onAppear { viewport = geometry.size }
      .accessibilityAction(named:Text(tr("阅读设置"))){controls.toggle()}
      .onChange(of: geometry.size) { viewport = $0 }
    }
  }
  @ViewBuilder private func pageButtons(_ view:NovelPresentation,font:CGFloat,start:Int,page:NovelPage,canAdvance:Bool) -> some View {
    if controls {HStack {
      Button(tr("上一页")) {
        let previous = NovelPage(
          text: text, cursor: start, box: viewport, fontSize: font, style: style, backwards: true)
        jump(view.source(offset: Int32(previous.next)), display: Int32(previous.next))
      }.disabled(start <= 0 || pending != nil || viewport == .zero)
      Spacer()
      Button(tr("下一页")) {
        jump(view.source(offset: Int32(page.next)), display: Int32(page.next))
      }
      .disabled(!canAdvance)
    }
    .fixedSize(horizontal: false, vertical: true)}
  }
  @ViewBuilder private var readerProgress: some View {
    if style?.novelShowStatus != false,let document {
      let progress=min(1,max(0,Double(sourcePosition)/Double(max(1,(document.text as NSString).length))))
      HStack { Text(title).lineLimit(1);Spacer();Text(progress,format:.percent.precision(.fractionLength(0))).monospacedDigit() }
        .font(.caption).foregroundColor(.secondary).accessibilityElement(children:.combine)
    }
  }
  @ViewBuilder private var progressSheet: some View {
    VStack(alignment:.leading,spacing:16){
      Text(tr("阅读进度")).font(.headline)
      Text(percent/100,format:.percent.precision(.fractionLength(0))).monospacedDigit()
      Slider(value:$percent,in:0...100,step:1).accessibilityLabel(tr("阅读进度"))
      HStack {
        Button(tr("取消"),role:.cancel){seeking=false}
        Spacer()
        Button(tr("跳转")){
          guard let document else{return}
          seeking=false
          jump(NovelRatioAnchor.offset(percent:percent,original:document.text as NSString))
        }.disabled(document==nil || pending != nil)
      }
    }.padding()
  }
  @ViewBuilder private var directorySheet: some View {
    VStack(alignment: .leading, spacing: 12) {
      Text(tr("章节目录")).font(.headline)
      TextField(tr("搜索章节"), text: $chapterFilter)
      Toggle(tr("倒序"), isOn: $descending)
      let matches = work.chapters.filter { chapterFilter.isEmpty || $0.title.localizedCaseInsensitiveContains(chapterFilter) }
      if matches.isEmpty { Text(tr("没有结果")).foregroundStyle(.secondary) }
      List(descending ? Array(matches.reversed()) : matches, id: \.id) { chapter in
        Button { goToChapter(chapter.id) } label: {
          HStack {
            Text(chapter.title)
            if chapter.id == key.chapterId { Image(systemName: "checkmark") }
          }
        }
      }
      Button(tr("取消")) { showingDirectory = false }.keyboardShortcut(.cancelAction)
    }.padding()
    #if os(macOS)
      .frame(minWidth: 480, minHeight: 320)
    #endif
  }
  @ViewBuilder private var searchSheet: some View {
    VStack(alignment: .leading, spacing: 12) {
      Text(tr("本章搜索")).font(.headline)
      TextField(tr("搜索正文"), text: $query).textFieldStyle(.roundedBorder)
      let matches = ChapterMatch.find(query, in: (document?.text ?? "") as NSString)
      if !query.isEmpty && matches.isEmpty { Text(tr("没有结果")).foregroundStyle(.secondary) }
      List(matches) { hit in
        Button(hit.excerpt) {
          searchingChapter = false
          jump(Int32(clamping: hit.id))
        }
      }
      Button(tr("取消")) { searchingChapter = false }
        .keyboardShortcut(.cancelAction)
    }.padding()
    #if os(macOS)
      .frame(minWidth: 480, minHeight: 320)
    #endif
  }
  @ViewBuilder private func notesSheet(_ panel:NovelNotePanel) -> some View {
    if let view, let document {
      let font = CGFloat(fontSize) * fontScale
      let start = cursor > 0 && Int(cursor) == text.length
        ? NovelPage(text: text, cursor: Int(cursor), box: viewport, fontSize: font, style: style, backwards: true).next
        : Int(cursor)
      let page = NovelPage(text: text, cursor: start, box: viewport, fontSize: font, style: style)
      NovelNotesView(session: session, key: key, work: work, panel: panel,
                     page: page.content, original: document.text, pageStart: start, anchor: sourcePosition,
                     presentation: view, tr: tr, close: { notePanel = nil }) { note in
        if note.chapterId == key.chapterId {
          notePanel = nil
          jump(Int32(clamping: note.offset))
        } else if let changeChapter {
          let next = ChapterKey(source: key.source, workId: key.workId, chapterId: note.chapterId)
          navigationAnchor = NovelReaderAnchor(key: next, offset: Int32(clamping: note.offset))
          notePanel = nil
          changeChapter(next)
        }
      }
    }
  }


  private func speak() {
    autoScroll=false
    do {
      try speech.speak(text,from:Int(cursor),speed:style?.novelSpeechRate ?? 0.5){ offset in
        guard !obscured,phase == .active,let view else{return}
        jump(view.source(offset:offset),display:offset,followingSpeech:true)
      }
      error = nil
    } catch { self.error = .speech }
  }

  private func repeatAction(_ failed: NovelFailure) {
    error = nil
    switch failed {
    case .load: retry += 1
    case .mode(let mode): switchMode(mode)
    case .font(let value): resize(to: value)
    case .style(let value): updateStyle(value)
    case .page(let position, let display): jump(position, display: display)
    case .speech: speak()
    }
  }

  private func load() async {
    do {
      let settings = try await session.novelSettings()
      let engine = settings.translateEngine ?? "google"
      let body: NovelDocument
      if let library {
        body = try await session.sourceNovel(library, key: key, locale: locale, engine: engine)
      } else {
        body = try await session.offlineNovel(key, locale: locale, engine: engine)
      }
      let saved = try await session.read(key)
      try Task.checkCancellation()
      fontSize = min(42, max(12, settings.novelFontSize ?? 22))
      style = settings
      sourcePosition = Int32(
        clamping: saved?.pageIndex ?? (work.historyChapter == key.chapterId ? work.historyPage : 0))
      if let requested = navigationAnchor, requested.key == key { sourcePosition = requested.offset }
      let length = (body.text as NSString).length
      sourcePosition = Int32(clamping: min(length, max(0, Int(sourcePosition))))
      updated = saved?.pageUpdatedMs ?? 0
      if !incognito && length > 0 {
        let stamp = max(updated + 1, Int64(Date().timeIntervalSince1970 * 1000))
        let visit = PageTurn(key: key, historyChapterId: key.chapterId, chapterTitle: title,
          pageIndex: Int64(sourcePosition), pageCount: Int64(length) + 1, updatedMs: stamp)
        updated = try await session.turnPage(visit).pageUpdatedMs ?? stamp
        try Task.checkCancellation()
      }
      document = body
      try render(body, mode)
      if navigationAnchor?.key == key { navigationAnchor = nil }
    } catch { if !Task.isCancelled { self.error = .load } }
  }

  private func render(_ body: NovelDocument, _ mode: NovelTextMode) throws {
    let next = try NovelPresentation(original: body.text, translation: body.translation, mode: mode)
    let at = next.displayed(offset: sourcePosition)
    text = next.text() as NSString
    view = next
    self.mode = mode
    cursor = at
  }

  private func switchMode(_ next: NovelTextMode) {
    guard let document else { return }
    speech.stop()
    do {
      try render(document, next)
      error = nil
    } catch { self.error = .mode(next) }
  }

  private func resize(to value: Double) {
    pending = Task {
      defer { pending = nil }
      do {
        try await session.setNovelFontSize(value)
        fontSize = value
        error = nil
      } catch { if !Task.isCancelled { self.error = .font(value) } }
    }
  }

  private func updateStyle(_ change: NovelStyleChange) {
    guard pending == nil else { return }
    pending = Task {
      defer { pending = nil }
      do {
        style = try await session.setNovelStyle(change)
        error = nil
      } catch { if !Task.isCancelled { self.error = .style(change) } }
    }
  }

  private func jump(_ position: Int32, display: Int32? = nil, followingSpeech: Bool = false) {
    guard pending == nil, let view, let document else { return }
    let original = document.text as NSString
    var anchor = min(original.length, max(0, Int(position)))
    if anchor < original.length && (0xdc00...0xdfff).contains(original.character(at: anchor)) {
      anchor -= 1
    }
    let next = display ?? view.displayed(offset: Int32(anchor))
    if !followingSpeech {speech.stop()}
    if Int32(anchor) == sourcePosition {
      cursor = next
      error = nil
      return
    }
    pending = Task {
      defer { pending = nil }
      do {
        if !incognito {
          let stamp = max(updated + 1, Int64(Date().timeIntervalSince1970 * 1000))
          let turn = PageTurn(
            key: key, historyChapterId: key.chapterId, chapterTitle: title,
            pageIndex: Int64(anchor),
            pageCount: Int64(original.length) + 1, updatedMs: stamp)
          try Task.checkCancellation()
          if phase == .active && !obscured {
            updated = try await session.turnReaderPage(turn).pageUpdatedMs ?? stamp
          } else {
            updated = try await session.turnPage(turn).pageUpdatedMs ?? stamp
          }
        }
        try Task.checkCancellation()
        sourcePosition = Int32(anchor)
        cursor = next
        error = nil
      } catch { if !Task.isCancelled { self.error = .page(position, display) } }
    }
  }
}

@MainActor private struct NovelNotesView: View {
  let session: ProgressSession
  let key: ChapterKey
  let work: LibraryWork
  let panel: NovelNotePanel
  let page: String
  let original: String
  let pageStart: Int
  let anchor: Int32
  let presentation: NovelPresentation
  let tr: (String) -> String
  let close: () -> Void
  let go: (NovelNote) -> Void
  @State private var rows: [NovelNote] = []
  @State private var editing: NovelNote?
  @State private var removing: NovelNote?
  @State private var draft = ""
  @State private var selection = NSRange(location: 0, length: 0)
  @State private var identifier = UUID().uuidString
  @State private var busy = false
  @State private var message: String?

  private var sourceRange: NSRange? {
    let body = original as NSString
    if panel == .bookmark {
      let at = min(max(Int(anchor), 0), body.length)
      return NSRange(location: at, length: min(60, body.length - at))
    }
    guard selection.location != NSNotFound, selection.length > 0,
          NSMaxRange(selection) <= (page as NSString).length else { return nil }
    let start = Int(presentation.source(offset: Int32(clamping: pageStart + selection.location)))
    let end = Int(presentation.source(offset: Int32(clamping: pageStart + NSMaxRange(selection))))
    guard start >= 0, end > start, end <= body.length else { return nil }
    return body.rangeOfComposedCharacterSequences(for: NSRange(location: start, length: end - start))
  }

  var body: some View {
    VStack(alignment: .leading, spacing: 12) {
      Text(tr(editing != nil ? "编辑标注" : panel == .list ? "书签与标注" : panel == .selection ? "添加标注" : "添加书签")).font(.headline)
      if let message { Text(tr(message)).foregroundStyle(.secondary) }
      if panel == .list && editing == nil {
        if rows.isEmpty && message == nil { Text(tr("暂无书签与标注")) }
        List(rows, id: \.id) { row in
          VStack(alignment: .leading, spacing: 6) {
            Button {
              guard work.chapters.contains(where: { $0.id == row.chapterId }) || row.chapterId == key.chapterId else {
                message = "章节不可用"; return
              }
              go(row)
            } label: {
              VStack(alignment: .leading) {
                Text(work.chapters.first(where: { $0.id == row.chapterId })?.title ?? row.chapterId).font(.caption)
                Text(row.quote).lineLimit(2)
                if !row.note.isEmpty { Text(row.note) }
              }
            }
            .accessibilityLabel(row.note.isEmpty ? (row.quote.isEmpty ? row.chapterId : row.quote) : row.note)
            .accessibilityValue(work.chapters.first(where: { $0.id == row.chapterId })?.title ?? row.chapterId)
            HStack {
              Button(tr("编辑标注")) { editing = row; draft = row.note; message = nil }
              Button(tr("删除"), role: .destructive) { removing = row }
            }
          }.buttonStyle(.borderless)
        }
        if message != nil { Button(tr("重试")) { Task { await refresh() } } }
        Button(tr("返回"), action: close).keyboardShortcut(.cancelAction)
      } else {
        if panel == .selection {
          NoteTextSelection(text: page, range: $selection).frame(minHeight: 100)
        } else if let editing {
          Text(editing.quote).lineLimit(3)
        } else if let range = sourceRange {
          Text((original as NSString).substring(with: (original as NSString).rangeOfComposedCharacterSequences(for: range))).lineLimit(3)
        }
        TextField(tr("备注"), text: $draft).textFieldStyle(.roundedBorder)
        HStack {
          Button(tr("取消")) {
            if editing != nil { editing = nil; draft = ""; message = nil; Task { await refresh() } }
            else { close() }
          }.keyboardShortcut(.cancelAction)
          Button(tr("保存")) { Task { await save() } }.disabled(editing == nil && sourceRange == nil)
        }
      }
    }.padding().disabled(busy)
    .task { if panel == .list { await refresh() } }
    .alert(tr("删除"), isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } }), presenting: removing) { note in
      Button(tr("删除"), role: .destructive) { Task { await remove(note) } }
      Button(tr("取消"), role: .cancel) {}
    } message: { note in Text(note.note.isEmpty ? note.quote : note.note) }
    #if os(macOS)
      .frame(minWidth: 380, minHeight: 280)
    #endif
  }

  private func refresh() async {
    do { rows = try await session.workNotes(key); message = nil }
    catch { message = "加载失败" }
  }

  private func save() async {
    guard !busy else { return }
    let prior = editing
    let time = Int64(Date().timeIntervalSince1970 * 1000)
    let entry: NovelNote
    if let prior {
      guard prior.time < 8_640_000_000_000_000 else { message = "保存失败，请重试"; return }
      entry = NovelNote(id: prior.id, uid: prior.uid, chapterId: prior.chapterId, offset: prior.offset,
                        quote: prior.quote, note: draft, time: max(time, prior.time + 1))
    } else if let range = sourceRange {
      let body = original as NSString
      let quote = range.length > 0 ? body.substring(with: body.rangeOfComposedCharacterSequences(for: range)) : ""
      entry = NovelNote(id: identifier, uid: key.source + ":" + key.workId, chapterId: key.chapterId,
                        offset: Int64(range.location), quote: quote, note: draft, time: time)
    } else { return }
    busy = true
    defer { busy = false }
    do {
      let target = ChapterKey(source: key.source, workId: key.workId, chapterId: entry.chapterId)
      try await session.changeNote(entry, in: target, previous: prior?.time)
      if prior == nil { close() } else { editing = nil; draft = ""; await refresh() }
    } catch { message = "保存失败，请重试" }
  }

  private func remove(_ note: NovelNote) async {
    guard !busy else { return }
    busy = true
    defer { busy = false }
    do {
      let target = ChapterKey(source: key.source, workId: key.workId, chapterId: note.chapterId)
      try await session.changeNote(note, in: target, previous: note.time, delete: true)
      await refresh()
    } catch { message = "保存失败，请重试" }
  }
}

#if os(iOS)
private struct NoteTextSelection: UIViewRepresentable {
  let text: String
  @Binding var range: NSRange
  final class Coordinator: NSObject, UITextViewDelegate {
    let parent: NoteTextSelection
    init(_ parent: NoteTextSelection) { self.parent = parent }
    func textViewDidChangeSelection(_ textView: UITextView) { parent.range = textView.selectedRange }
  }
  func makeCoordinator() -> Coordinator { Coordinator(self) }
  func makeUIView(context: Context) -> UITextView {
    let view = UITextView()
    view.text = text; view.isEditable = false; view.isSelectable = true
    view.font = .preferredFont(forTextStyle: .body); view.adjustsFontForContentSizeCategory = true
    view.delegate = context.coordinator
    return view
  }
  func updateUIView(_ view: UITextView, context: Context) {}
}
#elseif os(macOS)
private struct NoteTextSelection: NSViewRepresentable {
  let text: String
  @Binding var range: NSRange
  final class Coordinator: NSObject, NSTextViewDelegate {
    let parent: NoteTextSelection
    init(_ parent: NoteTextSelection) { self.parent = parent }
    func textViewDidChangeSelection(_ notification: Notification) {
      if let view = notification.object as? NSTextView { parent.range = view.selectedRange() }
    }
  }
  func makeCoordinator() -> Coordinator { Coordinator(self) }
  func makeNSView(context: Context) -> NSScrollView {
    let scroll = NSTextView.scrollableTextView()
    if let view = scroll.documentView as? NSTextView {
      view.string = text; view.isEditable = false; view.isSelectable = true
      view.font = .systemFont(ofSize: NSFont.systemFontSize); view.delegate = context.coordinator
    }
    return scroll
  }
  func updateNSView(_ view: NSScrollView, context: Context) {}
}
#endif
