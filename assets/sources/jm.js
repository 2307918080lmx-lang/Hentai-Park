/*
 * JMComic (禁漫天堂) — mobile app API.
 * - API domains rotate often: the current list is fetched from the official domain server (AES-ECB
 *   encrypted), with built-in fallbacks; failed requests automatically move on to the next domain.
 * - Each request carries token = md5(ts + secret) and tokenparam = "ts,version"; the `data` field of the
 *   response is AES-ECB encrypted with md5(ts + data secret).
 * - Images are scrambled into horizontal strips (count derived from md5(photoId + filename)); the host
 *   reassembles them natively using the `transform` descriptor returned with each page.
 */
Park.register({
  i18n: {
    "zh-Hant": {"未找到标签分组": "未找到標籤分組", "分组": "分組", "所选 API 线路不可用，请重新选择线路": "所選 API 線路無法使用，請重新選擇線路", "API 线路": "API 線路", "JM{value0} 不存在": "JM{value0} 不存在", "中文本子与韩漫资源丰富，支持连载分话、自动切换线路与图片还原": "中文字子與韓漫資源豐富，支援連載分話、自動切換線路與圖片還原", "作品": "作品", "分流 4": "分流 4", "单本": "單本", "可搜索作品名、作者、标签；直接输入车号（如 350234）可跳转作品。在「标签」范围输入 +全彩 +眼鏡 可同时匹配两项。": "可搜尋作品名、作者、標籤；直接輸入車號（如 350234）可跳轉作品。在「標籤」範圍輸入 +全彩 +眼鏡 可同時比對兩項。", "图片分流": "圖片分流", "所有禁漫线路均不可用": "所有禁漫線路均不可用", "搜索范围": "搜尋範圍", "最多喜欢": "最多喜歡", "最多图片": "最多圖片", "没有可随机的作品": "沒有可隨機的作品", "登场人物": "登場人物", "禁漫天堂": "禁漫天堂", "禁漫汉化组": "禁漫漢化組", "禁漫漢化組": "禁漫漢化組", "禁漫线路 {value0} 异常（HTTP {value1}）": "禁漫線路 {value0} 異常（HTTP {value1}）", "禁漫：{value0}": "禁漫：{value0}", "章节没有图片": "章節沒有圖片", "线路 1": "線路 1", "线路 2": "線路 2", "线路 3": "線路 3", "线路 4": "線路 4", "美漫": "美漫", "自动模式会在请求失败时依次尝试其他线路": "自動模式會在請求失敗時依次嘗試其他線路"},
    "ja": {"未找到标签分组": "タググループが見つかりません", "分组": "グループ", "所选 API 线路不可用，请重新选择线路": "選択した API 回線は利用できません。別の回線を選択してください。", "API 线路": "APIライン", "JM{value0} 不存在": "JM{value0}は存在しません", "中文本子与韩漫资源丰富，支持连载分话、自动切换线路与图片还原": "中国語の字幕と韓国語の漫画はリソースが豊富で、シリアル化、自動行切り替え、画像復元をサポートしています。", "作品": "作品", "分流 4": "サーバー 4", "单本": "単一コピー", "可搜索作品名、作者、标签；直接输入车号（如 350234）可跳转作品。在「标签」范围输入 +全彩 +眼鏡 可同时匹配两项。": "作品名・作者・タグで検索できます。作品 ID（例：350234）を入力すると直接開けます。タグ範囲で +全彩 +眼鏡 と入力すると両方に一致します。", "图片分流": "画像サーバー", "所有禁漫线路均不可用": "禁止されている漫画のセリフはすべて利用できません", "搜索范围": "検索範囲", "最多喜欢": "ほとんどの場合と同様に、", "最多图片": "ほとんどの写真", "没有可随机的作品": "ランダムな仕事は存在しない", "登场人物": "キャラクター", "禁漫天堂": "JMComic", "禁漫汉化组": "禁断の漫画中国語グループ", "禁漫漢化組": "禁断の漫画中国語グループ", "禁漫线路 {value0} 异常（HTTP {value1}）": "禁止された漫画行 {value0} 例外 (HTTP {value1})", "禁漫：{value0}": "禁断の漫画：{value0}", "章节没有图片": "章には絵がありません", "线路 1": "1行目", "线路 2": "2行目", "线路 3": "3行目", "线路 4": "4行目", "美漫": "アメリカンコミックス", "自动模式会在请求失败时依次尝试其他线路": "自動モードでは、リクエストが失敗した場合に他の行を順番に試行します。"},
    "ko": {"未找到标签分组": "태그 그룹을 찾을 수 없습니다", "分组": "그룹", "所选 API 线路不可用，请重新选择线路": "선택한 API 경로를 사용할 수 없습니다. 다른 경로를 선택하세요.", "API 线路": "API 라인", "JM{value0} 不存在": "JM{value0}가 존재하지 않습니다.", "中文本子与韩漫资源丰富，支持连载分话、自动切换线路与图片还原": "중국어 자막과 한국 만화의 풍부한 자원, 연재 및 분할 지원, 자동 줄바꿈 및 그림 복원 지원", "作品": "일하다", "分流 4": "서버 4", "单本": "단일 사본", "可搜索作品名、作者、标签；直接输入车号（如 350234）可跳转作品。在「标签」范围输入 +全彩 +眼鏡 可同时匹配两项。": "제목, 작가, 태그로 검색할 수 있습니다. 작품 ID(예: 350234)를 입력하면 바로 열립니다. 태그 범위에서 +全彩 +眼鏡을 입력하면 두 태그를 모두 검색합니다.", "图片分流": "이미지 서버", "所有禁漫线路均不可用": "금지된 만화 대사는 모두 사용할 수 없습니다.", "搜索范围": "검색범위", "最多喜欢": "가장 좋아하는 것", "最多图片": "대부분의 사진", "没有可随机的作品": "임의의 작품이 없습니다", "登场人物": "캐릭터", "禁漫天堂": "JMComic", "禁漫汉化组": "금지된 만화 중국어 그룹", "禁漫漢化組": "금단의 만화 중국어판 그룹", "禁漫线路 {value0} 异常（HTTP {value1}）": "금지된 만화 줄 {value0} 예외(HTTP {value1})", "禁漫：{value0}": "금지된 만화: {value0}", "章节没有图片": "챕터에 사진이 없습니다", "线路 1": "1호선", "线路 2": "2호선", "线路 3": "3호선", "线路 4": "4호선", "美漫": "미국 만화", "自动模式会在请求失败时依次尝试其他线路": "요청이 실패하면 자동 모드는 순차적으로 다른 라인을 시도합니다."},
    "en": {"未找到标签分组": "No tag groups found", "分组": "Group", "所选 API 线路不可用，请重新选择线路": "The selected API route is unavailable. Select a different route.", "API 线路": "API line", "JM{value0} 不存在": "JM{value0} does not exist", "中文本子与韩漫资源丰富，支持连载分话、自动切换线路与图片还原": "Chinese subtitles and Korean comics are rich in resources, supporting serialization, automatic line switching and picture restoration.", "作品": "Works", "分流 4": "Server 4", "单本": "Single copy", "可搜索作品名、作者、标签；直接输入车号（如 350234）可跳转作品。在「标签」范围输入 +全彩 +眼鏡 可同时匹配两项。": "Search by title, author or tag; enter a work ID (e.g. 350234) to open it directly. In the tag scope, enter +全彩 +眼鏡 to match both tags.", "图片分流": "Image server", "所有禁漫线路均不可用": "All prohibited comic lines are unavailable", "搜索范围": "Search scope", "最多喜欢": "Like most", "最多图片": "Most pictures", "没有可随机的作品": "There is no random work", "登场人物": "Characters on the stage", "禁漫天堂": "JMComic", "禁漫汉化组": "Forbidden comic Chinese group", "禁漫漢化組": "Forbidden comic Chinese group", "禁漫线路 {value0} 异常（HTTP {value1}）": "Forbidden comic line {value0} exception (HTTP {value1})", "禁漫：{value0}": "Forbidden comics: {value0}", "章节没有图片": "Chapter has no picture", "线路 1": "Line 1", "线路 2": "Line 2", "线路 3": "Line 3", "线路 4": "Line 4", "美漫": "American comics", "自动模式会在请求失败时依次尝试其他线路": "Automatic mode will try other lines in sequence when the request fails."},
    "es": {"未找到标签分组": "No se encontraron grupos de etiquetas", "分组": "Grupo", "所选 API 线路不可用，请重新选择线路": "La ruta API seleccionada no está disponible. Elige otra ruta.", "API 线路": "Línea API", "JM{value0} 不存在": "JM{value0} no existe", "中文本子与韩漫资源丰富，支持连载分话、自动切换线路与图片还原": "Amplios recursos de subtítulos chinos y cómics coreanos, que admiten serialización y división, cambio automático de líneas y restauración de imágenes.", "作品": "Obras", "分流 4": "Servidor 4", "单本": "Copia única", "可搜索作品名、作者、标签；直接输入车号（如 350234）可跳转作品。在「标签」范围输入 +全彩 +眼鏡 可同时匹配两项。": "Busca por título, autor o etiqueta; introduce el ID de una obra (p. ej., 350234) para abrirla directamente. En el ámbito de etiquetas, +全彩 +眼鏡 exige ambas.", "图片分流": "Servidor de imágenes", "所有禁漫线路均不可用": "Todas las líneas cómicas prohibidas no están disponibles", "搜索范围": "Alcance de la búsqueda", "最多喜欢": "Como la mayoría", "最多图片": "La mayoría de las imágenes", "没有可随机的作品": "No hay trabajo aleatorio", "登场人物": "Personajes en el escenario", "禁漫天堂": "JMComic", "禁漫汉化组": "Grupo chino cómico prohibido.", "禁漫漢化組": "Grupo chino cómico prohibido.", "禁漫线路 {value0} 异常（HTTP {value1}）": "Línea cómica prohibida {value0} excepción (HTTP {value1})", "禁漫：{value0}": "Cómics prohibidos: {value0}", "章节没有图片": "El capítulo no tiene imagen.", "线路 1": "Línea 1", "线路 2": "Línea 2", "线路 3": "Línea 3", "线路 4": "Línea 4", "美漫": "Cómics americanos", "自动模式会在请求失败时依次尝试其他线路": "El modo automático probará secuencialmente otras líneas si la solicitud falla"},
    "ru": {"未找到标签分组": "Группы тегов не найдены", "分组": "Группа", "所选 API 线路不可用，请重新选择线路": "Выбранный маршрут API недоступен. Выберите другой маршрут.", "API 线路": "Линия API", "JM{value0} 不存在": "JM{value0} не существует", "中文本子与韩漫资源丰富，支持连载分话、自动切换线路与图片还原": "Китайские субтитры и корейские комиксы богаты ресурсами, поддерживающими сериализацию, автоматическое переключение строк и восстановление изображений.", "作品": "Работы", "分流 4": "Сервер 4", "单本": "Единственный экземпляр", "可搜索作品名、作者、标签；直接输入车号（如 350234）可跳转作品。在「标签」范围输入 +全彩 +眼鏡 可同时匹配两项。": "Ищите по названию, автору или тегу; введите ID произведения (например, 350234), чтобы открыть его напрямую. В режиме тегов запрос +全彩 +眼鏡 требует оба тега.", "图片分流": "Сервер изображений", "所有禁漫线路均不可用": "Все запрещенные комиксы недоступны.", "搜索范围": "Область поиска", "最多喜欢": "Как и большинство", "最多图片": "Большинство фотографий", "没有可随机的作品": "Случайной работы нет.", "登场人物": "Персонажи на сцене", "禁漫天堂": "JMComic", "禁漫汉化组": "Запрещенная комическая китайская группа", "禁漫漢化組": "Запрещенная комическая китайская группа", "禁漫线路 {value0} 异常（HTTP {value1}）": "Исключение запрещенной строки комикса {value0} (HTTP {value1})", "禁漫：{value0}": "Запрещенные комиксы: {value0}", "章节没有图片": "В главе нет изображений", "线路 1": "Строка 1", "线路 2": "Строка 2", "线路 3": "Строка 3", "线路 4": "Строка 4", "美漫": "Американские комиксы", "自动模式会在请求失败时依次尝试其他线路": "Автоматический режим будет пробовать другие линии последовательно, если запрос не удался."},
    "ar": {"未找到标签分组": "لم يتم العثور على مجموعات الوسوم", "分组": "المجموعة", "所选 API 线路不可用，请重新选择线路": "مسار API المحدد غير متاح. اختر مسارًا آخر.", "API 线路": "خط API", "JM{value0} 不存在": "JM{value0} غير موجود", "中文本子与韩漫资源丰富，支持连载分话、自动切换线路与图片还原": "الترجمات الصينية والقصص المصورة الكورية غنية بالموارد، وتدعم التسلسل، والتبديل التلقائي للسطور، واستعادة الصورة.", "作品": "يعمل", "分流 4": "الخادم 4", "单本": "نسخة واحدة", "可搜索作品名、作者、标签；直接输入车号（如 350234）可跳转作品。在「标签」范围输入 +全彩 +眼鏡 可同时匹配两项。": "ابحث بالعنوان أو المؤلف أو الوسم؛ أدخل معرّف العمل (مثل 350234) لفتحه مباشرة. في نطاق الوسوم، اكتب ‎+全彩 +眼鏡‎ لمطابقة الوسمين.", "图片分流": "خادم الصور", "所有禁漫线路均不可用": "جميع الخطوط الكوميدية المحظورة غير متوفرة", "搜索范围": "نطاق البحث", "最多喜欢": "مثل معظم", "最多图片": "معظم الصور", "没有可随机的作品": "لا يوجد عمل عشوائي", "登场人物": "الشخصيات على المسرح", "禁漫天堂": "JMComic", "禁漫汉化组": "مجموعة صينية كوميدية محظورة", "禁漫漢化組": "مجموعة صينية كوميدية محظورة", "禁漫线路 {value0} 异常（HTTP {value1}）": "استثناء الخط الهزلي المحظور {value0} (HTTP {value1})", "禁漫：{value0}": "القصص المصورة المحرمة: {value0}", "章节没有图片": "الفصل ليس به صور", "线路 1": "السطر 1", "线路 2": "السطر 2", "线路 3": "السطر 3", "线路 4": "السطر 4", "美漫": "القصص المصورة الأمريكية", "自动模式会在请求失败时依次尝试其他线路": "سيحاول الوضع التلقائي الأسطر الأخرى بالتسلسل عند فشل الطلب."},
  },
  key: 'jm',
  name: '禁漫天堂',
  version: '0.0.20', minAppVersion: '0.9.2',
  type: 'comic',
  category: 'doujin',
  color: '#F7841E',
  icon: 'https://18comic.vip/favicon.ico',
  description: '中文本子与韩漫资源丰富，支持连载分话、自动切换线路与图片还原',
  homepage: 'https://18comic.vip',
  domains: [
    '18comic.vip', 'www.cdnhjk.net', 'www.cdngwc.cc', 'www.cdngwc.net',
    'www.cdngwc.club', 'www.cdnutc.me', 'www.cdnutc.cc', 'www.cdnutc.club',
  ],
  language: 'zh',
  linkPatterns: [
    '(?:18comic|jmcomic|jm-?comic|18-comic)[\\w.-]*\\.\\w+/(?:album|photo)s?/(\\d{3,9})',
    '(?:^|[^a-zA-Z0-9])[Jj][Mm]\\s*[-_:：#]?\\s*(\\d{3,9})(?!\\d)',
  ],
  idPattern: '^(?:[Jj][Mm])?(\\d{3,9})$',
  idExample: 'JM350234',
  imageHeaders: {
    Referer: 'https://18comic.vip/',
  },

  settings: [
    {
      key: 'apiDomain',
      type: 'select',
      label: 'API 线路',
      description: '自动模式会在请求失败时依次尝试其他线路',
      default: 'auto',
      options: [
        { value: 'auto', label: '自动' },
        { value: '0', label: '线路 1' },
        { value: '1', label: '线路 2' },
        { value: '2', label: '线路 3' },
        { value: '3', label: '线路 4' },
      ],
    },
    {
      key: 'imageStream',
      type: 'select',
      label: '图片分流',
      default: 'auto',
      options: [
        { value: 'auto', label: '自动' },
        { value: '1', label: '分流 1' },
        { value: '2', label: '分流 2' },
        { value: '3', label: '分流 3' },
        { value: '4', label: '分流 4' },
      ],
    },
  ],

  rankings: [{ key: 'ranking', label: '排行榜', category: 'doujin', metric: '站内热度', feed: 'ranking' }],
  defaultFeed: 'promote',
  feeds: [
    { key: 'promote', label: '推荐' },
    { key: 'latest', label: '最新' },
    {
      key: 'ranking',
      label: '排行榜',
      options: [
        {
          key: 'period',
          label: '周期',
          default: 'mv_m',
          values: [
            { value: 'mv_t', label: '日榜' },
            { value: 'mv_w', label: '周榜' },
            { value: 'mv_m', label: '月榜' },
            { value: 'mv', label: '总榜' },
          ],
        },
      ],
    },
    {
      key: 'category',
      label: '分类',
      options: [
        {
          key: 'category',
          label: '分类',
          default: 'doujin',
          values: [
            { value: 'doujin', label: '同人' },
            { value: 'single', label: '单本' },
            { value: 'short', label: '短篇' },
            { value: 'hanman', label: '韩漫' },
            { value: 'meiman', label: '美漫' },
            { value: 'another', label: '其他' },
            { value: 'doujin_cosplay', label: 'Cosplay' },
            { value: '3D', label: '3D' },
            { value: '禁漫漢化組', label: '禁漫汉化组' },
          ],
        },
        {
          key: 'sort',
          label: '排序',
          default: 'mr',
          values: [
            { value: 'mr', label: '最新' },
            { value: 'mv', label: '最多观看' },
            { value: 'mv_w', label: '本周热门' },
            { value: 'tf', label: '最多喜欢' },
            { value: 'mp', label: '最多图片' },
          ],
        },
      ],
    },
    {
      key: 'tags',
      label: '类别',
      options: [
        {
          key: 'kind',
          label: '类别',
          default: 'latest',
          values: [
            { value: 'latest', label: '最新A漫' },
            { value: 'cosplay', label: '角色扮演' },
            { value: '3D', label: '3D' },
            { value: 'library', label: '禁漫书库' },
          ],
        },
        {
          key: 'hot',
          label: '热门成人主题',
          type: 'multi',
          default: [],
          values: [
            { value: '乳汁', label: '乳汁' },
            { value: '王者荣耀', label: '王者荣耀' },
            { value: '丰满', label: '丰满' },
            { value: '兄妹', label: '兄妹' },
            { value: 'Gyou', label: 'Gyou' },
            { value: '活火山', label: '活火山' },
            { value: '真。网友大推', label: '真。网友大推' },
            { value: '韩漫天花板', label: '韩漫天花板' },
            { value: '珠希副社', label: '珠希副社' },
            { value: '韶多小可爱', label: '韶多小可爱' },
          ],
        },
        {
          key: 'theme',
          label: '主题A漫',
          type: 'multi',
          default: [],
          values: [
            { value: '无修正', label: '无修正' },
            { value: '剧情向', label: '剧情向' },
            { value: '青年漫', label: '青年漫' },
            { value: '校服', label: '校服' },
            { value: '纯爱', label: '纯爱' },
            { value: '人妻', label: '人妻' },
            { value: '教师', label: '教师' },
            { value: '百合', label: '百合' },
            { value: 'Yaoi', label: 'Yaoi' },
            { value: '性转', label: '性转' },
            { value: 'NTR', label: 'NTR' },
            { value: '女装', label: '女装' },
            { value: '痴女', label: '痴女' },
            { value: '全彩', label: '全彩' },
            { value: '女性向', label: '女性向' },
            { value: '完结', label: '完结' },
            { value: '禁漫汉化组', label: '禁漫汉化组' },
          ],
        },
        {
          key: 'role',
          label: '角色 / 扮演',
          type: 'multi',
          default: [],
          values: [
            { value: '御姐', label: '御姐' },
            { value: '熟女', label: '熟女' },
            { value: '巨乳', label: '巨乳' },
            { value: '贫乳', label: '贫乳' },
            { value: '女性支配', label: '女性支配' },
            { value: '教师', label: '教师' },
            { value: '女仆', label: '女仆' },
            { value: '护士', label: '护士' },
            { value: '泳装', label: '泳装' },
            { value: '眼镜', label: '眼镜' },
            { value: '连裤袜', label: '连裤袜' },
            { value: '其他制服', label: '其他制服' },
            { value: '兔女郎', label: '兔女郎' },
          ],
        },
        {
          key: 'play',
          label: '特殊PLAY',
          type: 'multi',
          default: [],
          values: [
            { value: '群交', label: '群交' },
            { value: '足交', label: '足交' },
            { value: '束缚', label: '束缚' },
            { value: '肛交', label: '肛交' },
            { value: '阿黑颜', label: '阿黑颜' },
            { value: '药物', label: '药物' },
            { value: '扶他', label: '扶他' },
            { value: '调教', label: '调教' },
            { value: '野外露出', label: '野外露出' },
            { value: '催眠', label: '催眠' },
            { value: '自慰', label: '自慰' },
            { value: '触手', label: '触手' },
            { value: '兽交', label: '兽交' },
            { value: '亚人', label: '亚人' },
            { value: '怪物女孩', label: '怪物女孩' },
            { value: '皮物', label: '皮物' },
            { value: 'ryona', label: 'ryona' },
            { value: '骑大车', label: '骑大车' },
          ],
        },
        {
          key: 'other',
          label: '其他',
          type: 'multi',
          default: [],
          values: [
            { value: 'CG', label: 'CG' },
            { value: '重口', label: '重口' },
            { value: '猎奇', label: '猎奇' },
            { value: '非H', label: '非H' },
            { value: '血腥暴力', label: '血腥暴力' },
            { value: '站长推荐', label: '站长推荐' },
          ],
        },
        {
          key: 'sort',
          label: '排序',
          default: 'mr',
          values: [
            { value: 'mr', label: '最新' },
            { value: 'mv', label: '最多观看' },
            { value: 'mv_w', label: '本周热门' },
            { value: 'tf', label: '最多喜欢' },
            { value: 'mp', label: '最多图片' },
          ],
        },
      ],
    },
  ],

  searchHint: '可搜索作品名、作者、标签；直接输入车号（如 350234）可跳转作品。在「标签」范围输入 +全彩 +眼鏡 可同时匹配两项。',
  searchFilters: [
    {
      key: 'sort',
      label: '排序',
      default: 'mr',
      values: [
        { value: 'mr', label: '最新' },
        { value: 'mv', label: '最多观看' },
        { value: 'mv_m', label: '本月热门' },
        { value: 'mv_w', label: '本周热门' },
        { value: 'mv_t', label: '今日热门' },
        { value: 'tf', label: '最多喜欢' },
        { value: 'mp', label: '最多图片' },
      ],
    },
    {
      key: 'mainTag',
      label: '搜索范围',
      default: '0',
      values: [
        { value: '0', label: '全部' },
        { value: '1', label: '作品' },
        { value: '2', label: '作者' },
        { value: '3', label: '标签' },
        { value: '4', label: '登场人物' },
      ],
    },
  ],

  APP_VERSION: '2.0.16',
  TOKEN_SECRET: '18comicAPPContent',
  DATA_SECRET: '185Hcomic3PAPP7R',
  DOMAIN_SECRET: 'diosfjckwpqpdfjkvnqQjsik',
  DOMAIN_SERVERS: [
    'https://rup4a04-c02.tos-cn-hongkong.bytepluses.com/newsvr-2025.txt',
    'https://rup4a04-c01.tos-ap-southeast-1.bytepluses.com/newsvr-2025.txt',
    'https://rup4a04-c03.tos-cn-beijing.bytepluses.com.cn/newsvr-2025.txt',
  ],
  FALLBACK_IMAGE_HOST: 'https://cdn-msp.jmapinodeudzn.net',
  UA: 'Mozilla/5.0 (Linux; Android 10; K; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/130.0.0.0 Mobile Safari/537.36',

  async init() {
    const hosts = this.domains.filter(host => host !== '18comic.vip');
    this.apiHosts = hosts;
    const cached = this.store.get('domains') || [];
    this.routes = cached.filter(host => hosts.includes(host));
    if (!this.routes.length) this.routes = hosts.slice();
    this.imageHost = this.store.get('imageHost') || this.FALLBACK_IMAGE_HOST;
    this.preferred = 0;
    const lastRefresh = this.store.get('domainsAt', 0);
    if (Date.now() - lastRefresh > 6 * 3600 * 1000) await this.refreshDomains().catch(() => {});
    await this.refreshImageHost().catch(() => {});
  },

  async onSettingsChanged() {
    await this.refreshImageHost().catch(() => {});
  },

  async decrypt(data, secret) {
    const text = await Park.crypto.aesEcbDecrypt(String(data).trim(), await Park.crypto.md5Hex(secret));
    const start = text.search(/[[{]/);
    const end = Math.max(text.lastIndexOf('}'), text.lastIndexOf(']'));
    return JSON.parse(text.slice(start, end + 1));
  },

  async refreshDomains() {
    for (const url of this.DOMAIN_SERVERS) {
      try {
        const res = await this.http.get(url, { timeout: 8000 });
        if (!res.ok) continue;
        const body = String(res.body).replace(/^[^\x00-\x7f]+/, '');
        const json = await this.decrypt(body, this.DOMAIN_SECRET);
        const routes = Array.isArray(json.Server) ? json.Server.filter(host => this.apiHosts.includes(host)) : [];
        if (routes.length) {
          this.routes = [...new Set(routes)].slice(0, 6);
          this.store.set('domains', this.routes);
          this.store.set('domainsAt', Date.now());
          return this.routes;
        }
      } catch (e) {
        /* try next server */
      }
    }
    return this.routes;
  },

  async refreshImageHost() {
    const automatic = !this.config.imageStream || this.config.imageStream === 'auto';
    if (automatic && (!this.config.apiDomain || this.config.apiDomain === 'auto')) await this.ensureRoute();
    const stream = automatic ? this.selectedStream || '1' : this.config.imageStream;
    const setting = await this.api('/setting', { app_img_shunt: stream, express: '' });
    if (this.validImageHost(setting?.img_host)) {
      this.imageHost = String(setting.img_host).replace(/\/$/, '');
      this.store.set('imageHost', this.imageHost);
      const route = this.store.get('route');
      if (route) this.store.set('route', { ...route, imageHost: this.imageHost });
    }
  },

  async routeFingerprint() {
    const host = this.store.get('route')?.host || this.routes[0];
    try {
      const response = await this.http.get(`https://${host}/cdn-cgi/trace`, { mode: 'native', timeout: 4000 });
      const ip = response.ok && String(response.body).match(/^ip=([0-9a-fA-F:.]+)$/m)?.[1];
      return ip ? Park.crypto.sha256Hex(ip) : null;
    } catch (_) { return null; }
  },

  async ensureRoute() {
    if (this.routePending) return this.routePending;
    this.routePending = (async () => {
      const fingerprint = await this.routeFingerprint();
      const previous = this.store.get('route');
      let signature = `${this.routes.join('|')}:${this.config.imageStream || 'auto'}`;
      const reusable = fingerprint && previous?.fingerprint === fingerprint && previous.signature === signature && this.routes.includes(previous.host);
      let route = previous;
      if (!reusable) {
        let selected;
        try {
          selected = await this.probeRoutes();
        } catch (error) {
          if (!this.canSwitchRoute(error)) throw error;
          const before = this.routes.join('|');
          await this.refreshDomains();
          if (!this.routes.length || this.routes.join('|') === before) throw error;
          selected = await this.probeRoutes();
          signature = `${this.routes.join('|')}:${this.config.imageStream || 'auto'}`;
        }
        route = { ...selected, fingerprint, signature };
      }
      this.preferred = this.routes.indexOf(route.host);
      this.selectedStream = route.stream;
      if (route.imageHost) { this.imageHost = route.imageHost; this.store.set('imageHost', route.imageHost); }
      this.store.set('route', route);
      if (!reusable) route.fingerprint = await this.routeFingerprint();
      this.store.set('route', route);
      await this.store.flush();
      return route;
    })();
    try { return await this.routePending; } finally { this.routePending = null; }
  },

  validImageHost(value) {
    return typeof value === 'string' && /^https:\/\/[a-z0-9.-]+\/?$/i.test(value);
  },

  async catalogSample(host) {
    const sample = await this.requestApi(host, '/categories/filter', { page: 1, order: '', c: '0', o: 'mr' });
    const rows = sample?.content ?? sample?.list;
    if (!Array.isArray(rows)) throw Park.error('PARSE', '站点返回了无效结果');
    return rows;
  },

  async probeRoutes() {
    const stream = this.config.imageStream && this.config.imageStream !== 'auto' ? this.config.imageStream : '1';
    const probes = await Promise.allSettled(this.routes.map(async host => {
      const start = Date.now();
      const setting = await this.requestApi(host, '/setting', { app_img_shunt: stream, express: '' });
      const imageHost = this.validImageHost(setting?.img_host) ? setting.img_host : undefined;
      // 部分响应只提供应用版本与地区。此时用业务结果验证 API 线路。
      const sample = imageHost ? undefined : await this.catalogSample(host);
      return { host, setting, imageHost, sample, ms: Date.now() - start };
    }));
    const candidates = probes.filter(result => result.status === 'fulfilled').map(result => result.value);
    candidates.sort((a, b) => {
      const mainland = x => x.setting?.is_cn === 1 && x.setting?.cn_base_url === `https://${x.host}` ? 0 : 1;
      return mainland(a) - mainland(b) || a.ms - b.ms;
    });
    const best = candidates[0];
    if (!best) {
      // 优先保留登录、验证等需要用户处理的失败，其次返回首条线路的真实故障。
      const failures = probes.filter(result => result.status === 'rejected');
      const failure = failures.find(result => !this.canSwitchRoute(result.reason)) || failures[0];
      if (failure) throw failure.reason;
      throw Park.error('NETWORK', '所有禁漫线路均不可用');
    }
    let selected = { stream, imageHost: best.imageHost };
    if (!this.config.imageStream || this.config.imageStream === 'auto') {
      const sample = best.sample ?? await this.catalogSample(best.host).catch(() => []);
      const sampleId = sample[0]?.id;
      const images = (await Promise.all(['1', '2', '3', '4'].map(async value => {
        try {
          if (!/^\d+$/.test(String(sampleId))) return null;
          const setting = await this.requestApi(best.host, '/setting', { app_img_shunt: value, express: '' });
          if (!this.validImageHost(setting?.img_host)) return null;
          const start = Date.now();
          const response = await this.http.get(`${String(setting.img_host).replace(/\/$/, '')}/media/albums/${sampleId}_3x4.jpg`, {
            mode: 'native', timeout: 6000, responseType: 'base64', headers: { Range: 'bytes=0-1023' },
          });
          if (!response.ok || !String(response.body).startsWith('/9j/')) return null;
          return { stream: value, imageHost: setting.img_host, ms: Date.now() - start };
        } catch (_) { return null; }
      }))).filter(Boolean).sort((a, b) => a.ms - b.ms);
      if (images.length) selected = images[0];
    }
    return { host: best.host, stream: selected.stream, imageHost: selected.imageHost };
  },

  async requestApi(domain, path, params, form) {
    const ts = Math.floor(Date.now() / 1000);
    const headers = this.headers(ts);
    headers.token = await Park.crypto.md5Hex(`${ts}${this.TOKEN_SECRET}`);
    const res = await this.http.request({ url: `https://${domain}${path}`, method: form ? 'POST' : 'GET', params, form, headers, timeout: 8000, mode: 'native' });
    // 网关和登录错误可能返回 HTML，先读取状态，不能让 JSON 解析失败覆盖原因。
    if (res.status === 401) throw Park.error('LOGIN_REQUIRED', '需要登录', { status: 401 });
    if (!res.ok) {
      const code = [408, 504].includes(res.status) ? 'TIMEOUT' : res.status === 429 ? 'RATE_LIMITED' : res.status === 404 ? 'NOT_FOUND' : 'HTTP';
      throw Park.error(code, '禁漫线路 {value0} 异常（HTTP {value1}）', {
        status: res.status, params: { value0: domain, value1: String(res.status) },
      });
    }
    const json = res.json();
    if (json.code === 401) throw Park.error('HTTP', '禁漫线路 {value0} 异常（HTTP {value1}）', {
      params: { value0: domain, value1: '401' },
    });
    if (json.code !== undefined && json.code !== 200) {
      const msg = json.errorMsg || json.message || `code ${json.code}`;
      if (/不存在|not found|找不到/i.test(msg)) throw Park.error('NOT_FOUND', msg);
      throw Park.error('HTTP', '禁漫：{value0}', { params: {value0: msg} });
    }
    return typeof json.data === 'string' ? this.decrypt(json.data, `${ts}${this.DATA_SECRET}`) : json.data;
  },

  domainOrder() {
    const fixed = this.config.apiDomain;
    if (fixed !== undefined && fixed !== 'auto') {
      if (!this.routes[Number(fixed)]) throw Park.error('CONFIG', '所选 API 线路不可用，请重新选择线路');
      return [Number(fixed)];
    }
    const order = [];
    for (let i = 0; i < this.routes.length; i++) order.push((this.preferred + i) % this.routes.length);
    return order;
  },

  // 连接、网关或单条线路响应异常可在自动模式切换，登录、验证与限流按原始错误返回。
  canSwitchRoute(error) {
    return ['NETWORK', 'TIMEOUT', 'PARSE'].includes(error?.code)
      || (error?.code === 'HTTP' && error.status >= 500);
  },

  headers(ts) {
    return {
      Accept: '*/*',
      'Accept-Language': 'zh-CN,zh;q=0.9,en-US;q=0.8,en;q=0.7',
      Origin: 'https://localhost',
      Referer: 'https://localhost/',
      'X-Requested-With': 'com.example.app',
      'User-Agent': this.UA,
      Authorization: 'Bearer',
      tokenparam: `${ts},${this.APP_VERSION}`,
    };
  },

  /** Calls an API path on the first working domain and returns the decrypted `data`. */
  async api(path, params, form) {
    const automatic = !this.config.apiDomain || this.config.apiDomain === 'auto';
    if (automatic) await this.ensureRoute();
    let lastError = null;
    let refreshed = false;
    while (true) {
      for (const index of this.domainOrder()) {
        const domain = this.routes[index];
        try {
          const data = await this.requestApi(domain, path, params, form);
          this.preferred = index;
          return data;
        } catch (err) {
          if (!automatic || form || !this.canSwitchRoute(err)) throw err;
          this.store.set('route', null);
          lastError = err;
          continue;
        }
      }
      // 线路可能在缓存到期前轮换，全部失败后刷新一次再重试。
      if (refreshed) break;
      refreshed = true;
      const before = this.routes.join('|');
      try { await this.refreshDomains(); } catch (_) {}
      if (!this.routes.length || this.routes.join('|') === before) break;
    }
    throw lastError || Park.error('NETWORK', '所有禁漫线路均不可用');
  },

  cover(id) {
    return `${this.imageHost}/media/albums/${id}_3x4.jpg`;
  },

  cleanText(value) {
    return String(value || '').replace(/[\u0000-\u001f\u007f]+/g, ' ').replace(/\s+/g, ' ').trim();
  },

  toItem(e) {
    const cat = this.cleanText((e.category && e.category.title) || '');
    const sub = this.cleanText((e.category_sub && e.category_sub.title) || '');
    return {
      id: String(e.id),
      title: this.cleanText(e.name) || `JM${e.id}`,
      subtitle: this.cleanText(Array.isArray(e.author) ? e.author.join(', ') : e.author),
      cover: this.cover(e.id),
      coverAspect: 0.75,
      category: sub && sub !== cat ? `${cat}·${sub}` : cat,
      likes: Park.utils.toInt(e.likes),
      views: Park.utils.toInt(e.total_views),
      uploaded: e.update_at ? Park.utils.formatDate(e.update_at) : '',
    };
  },

  pageOf(data, page) {
    const rows = data?.content ?? data?.list;
    if (!Array.isArray(rows)) throw Park.error('PARSE', '站点返回了无效结果');
    const items = rows.map((e) => this.toItem(e));
    const total = Park.utils.toInt(data.total, 0);
    const totalPages = total ? Math.ceil(total / 80) : null;
    return { items, page, totalPages, total, hasNext: totalPages ? page < totalPages : items.length >= 80 };
  },


  themeGroups: {
    hot: ['乳汁', '王者荣耀', '丰满', '兄妹', 'Gyou', '活火山', '真。网友大推', '韩漫天花板', '珠希副社', '韶多小可爱'],
    theme: ['无修正', '剧情向', '青年漫', '校服', '纯爱', '人妻', '教师', '百合', 'Yaoi', '性转', 'NTR', '女装', '痴女', '全彩', '女性向', '完结', '禁漫汉化组'],
    role: ['御姐', '熟女', '巨乳', '贫乳', '女性支配', '教师', '女仆', '护士', '泳装', '眼镜', '连裤袜', '其他制服', '兔女郎'],
    play: ['群交', '足交', '束缚', '肛交', '阿黑颜', '药物', '扶他', '调教', '野外露出', '催眠', '自慰', '触手', '兽交', '亚人', '怪物女孩', '皮物', 'ryona', '骑大车'],
    other: ['CG', '重口', '猎奇', '非H', '血腥暴力', '站长推荐'],
  },

  pickedTags(options) {
    const picked = [];
    const seen = new Set();
    for (const [key, allowed] of Object.entries(this.themeGroups)) {
      const raw = options[key];
      const list = Array.isArray(raw) ? raw : raw ? [raw] : [];
      for (const item of list) {
        const name = String(item || '').trim();
        if (!name) continue;
        if (!allowed.includes(name)) throw Park.error('CONFIG', '筛选参数无效');
        if (seen.has(name)) continue;
        seen.add(name);
        picked.push(name);
      }
    }
    return picked;
  },

  async themeFeed(options, page) {
    const kind = String(options.kind || 'latest');
    if (!['latest', 'cosplay', '3D', 'library'].includes(kind)) throw Park.error('CONFIG', '筛选参数无效');
    const sort = String(options.sort || 'mr');
    const tags = this.pickedTags(options);
    const extra = kind === 'cosplay' ? '角色扮演' : kind === '3D' ? '3D' : kind === 'library' ? '禁漫书库' : '';
    if (extra && !tags.includes(extra)) tags.unshift(extra);
    if (!tags.length) return this.filter('0', sort, page);
    // /categories/filter 的 c 只认站点分类，标签名会被忽略并退回全部最新。
    // 单选和多选都走 +标签 搜索，结果才会按作品标签收窄。
    const data = await this.api('/search', {
      search_query: tags.map((name) => '+' + name).join(' '),
      page,
      o: sort,
      main_tag: '0',
    });
    return this.pageOf(data, page);
  },

  async feed(key, req) {
    const page = Math.max(1, req.page || 1);
    const o = req.options || {};
    if (key === 'promote') {
      const data = await this.api('/promote', { page: 0 });
      if (!Array.isArray(data)) throw Park.error('PARSE', '站点返回了无效结果');
      const sections = data
        .filter((s) => !['library', 'novels'].includes(s.type) && Array.isArray(s.content) && s.content.length)
        .map((s) => ({ title: String(s.title || '').replace(/→.*$/, '').trim(), items: s.content.map((e) => this.toItem(e)) }));
      return { sections, page: 1, hasNext: false };
    }
    if (key === 'latest') return this.filter('0', 'mr', page);
    if (key === 'ranking') return this.filter('0', o.period || 'mv_m', page);
    if (key === 'tags') return this.themeFeed(o, page);
    return this.filter(o.category || 'doujin', o.sort || 'mr', page);
  },

  async filter(category, order, page) {
    const data = await this.api('/categories/filter', { page, order: '', c: category, o: order });
    return this.pageOf(data, page);
  },

  async search(req) {
    const page = Math.max(1, req.page || 1);
    const f = req.filters || {};
    const keyword = String(req.keyword || '').trim().replace(/^jm\s*(?=\d+$)/i, '');
    // The search endpoint returns nothing without a keyword: browse everything in the chosen order instead.
    if (!keyword) return this.filter('0', f.sort || 'mr', page);
    const data = await this.api('/search', {
      search_query: keyword,
      page,
      o: f.sort || 'mr',
      main_tag: f.mainTag || '0',
    });
    if (data && data.redirect_aid) {
      const d = await this.detail(String(data.redirect_aid));
      return { items: [d], page: 1, totalPages: 1, hasNext: false };
    }
    return this.pageOf(data, page);
  },

  async random() {
    const first = await this.filter('0', 'mr', 1);
    const pages = Math.max(1, Math.min(first.totalPages || 1, 200));
    const page = 1 + Math.floor(Math.random() * pages);
    const listing = page === 1 ? first : await this.filter('0', 'mr', page);
    const items = listing.items.length ? listing.items : first.items;
    if (!items.length) throw Park.error('NOT_FOUND', '没有可随机的作品');
    return items[Math.floor(Math.random() * items.length)].id;
  },

  resolveContentLink(value) {
    let url; try { url = new URL(String(value)); } catch (_) { return null; }
    if (!['https:', 'http:'].includes(url.protocol) || url.username || url.password || url.port ||
        !['18comic.vip', 'www.18comic.vip'].includes(url.hostname)) return null;
    const match = /^\/albums?\/(\d{3,9})\/?$/.exec(url.pathname);
    return match ? {type: 'work', id: match[1]} : {type: 'external', url: url.href};
  },

  commentBody(html) {
    return Park.comments.html(html, this.homepage).flatMap(part => {
      if (part.type !== 'text') return [part];
      const out = [], value = part.text || '', pattern = /(?:\bJM\s*[-_:：#]?\s*|车号\s*[:：#]?\s*)([1-9]\d{2,8})(?!\d)|([1-9]\d{4,6})(?!\d)/gi;
      let start = 0, match;
      while ((match = pattern.exec(value))) {
        const before = value.slice(0, match.index), after = value.slice(pattern.lastIndex);
        const explicit = !!match[1];
        if (/[\w./:@%?=&+\-]$/.test(before) || /^[\w./:@%?=&+\-]/.test(after)) continue;
        if (!explicit && (/(?:^|[^\d])(?:第|楼层|楼|数量|金额|点赞|阅读|浏览|版本|日期|价格|页数)\s*$/.test(before) ||
            /^\s*(?:年|月|日|时|分|秒|楼|层|元|个|次|张|页|赞|条|views?\b|likes?\b|pages?\b)/i.test(after))) continue;
        if (match.index > start) out.push({type: 'text', text: value.slice(start, match.index)});
        out.push({type: 'link', text: match[0], url: this.homepage + '/album/' + (match[1] || match[2]) + '/'});
        start = pattern.lastIndex;
      }
      if (start < value.length) out.push({type: 'text', text: value.slice(start)});
      return out;
    });
  },

  async comments(value, req = {}) {
    const id = String(value), page = Math.max(1, Math.floor(Number(req.page) || 1));
    if (!/^\d{3,9}$/.test(id)) throw Park.error('NOT_FOUND', '作品编号无效');
    if (req.parentId) throw Park.error('UNSUPPORTED', '此内容暂不支持评论');
    const data = await this.api('/forum', {mode: 'manhua', aid: id, page});
    if (!Array.isArray(data?.list) || !/^\d+$/.test(String(data.total))) throw Park.error('PARSE', '评论数据无效');
    const parse = (c, parentId) => {
      if (!c.CID || typeof c.content !== 'string') throw Park.error('PARSE', '评论数据无效');
      const replies = (Array.isArray(c.replys) ? c.replys : []).map(r => parse(r, String(c.CID))).filter(r => r.body.length);
      return {id: String(c.CID), author: {name: String(c.nickname || c.username || c.name || ''),
        avatar: Park.comments.url(c.photo, this.imageHost) || undefined}, body: this.commentBody(c.content),
        date: c.addtime || c.update_at, likes: Number(c.likes) || 0, spoiler: c.spoiler === true || String(c.spoiler) === '1',
        parentId: parentId || (Number(c.parent_CID) ? String(c.parent_CID) : undefined), replies,
        replyCount: replies.length};
    };
    return {items: data.list.map(c => parse(c)).filter(c => c.body.length), total: Number(data.total), hasNext: page * 10 < Number(data.total)};
  },

  async detail(id) {
    const aid = String(id).replace(/^jm/i, '');
    const d = await this.api('/album', { id: aid });
    if (!d || !d.name) throw Park.error('NOT_FOUND', 'JM{value0} 不存在', { params: {value0: aid} });
    const series = (d.series || []).slice().sort((a, b) => Number(a.sort) - Number(b.sort));
    const chapters = series.length
      ? series.map((e) => ({ id: String(e.id), title: String(e.name || '').trim() || `第 ${e.sort} 话` }))
      : null;
    // 站点可能用空字符串占位。跳过空项，保留真实名称和对应的搜索语法。
    const names = (list) => (list || []).filter((name) => typeof name === 'string' && name.trim());
    const authors = names(d.author);
    const group = (label, list, mainTag) =>
      list.length
        ? { namespace: label, label, tags: list.map((name) => ({
          name, keyword: name, filters: { mainTag },
          searchTerm: mainTag === '3' && /^[^\s+"|-]+$/u.test(name) ? '+' + name : undefined,
        })) }
        : null;
    return {
      id: aid,
      title: this.cleanText(d.name) || `JM${aid}`,
      subtitle: `JM${aid}`,
      cover: this.cover(aid),
      url: `https://18comic.vip/album/${aid}/`,
      authors,
      pages: Park.utils.toInt(d.total_photos, 0),
      likes: Park.utils.toInt(d.likes),
      views: Park.utils.toInt(d.total_views),
      uploaded: Park.utils.formatDate(d.addtime),
      description: String(d.description || '').trim(),
      comments: Park.utils.toInt(d.comment_total),
      tags: [
        group('作者', authors, '2'),
        group('作品', names(d.works), '1'),
        group('登场人物', names(d.actors), '4'),
        group('标签', names(d.tags), '3'),
      ].filter(Boolean),
      chapters,
      related: (d.related_list || []).map((e) => this.toItem(e)),
    };
  },

  /** Number of strips an image was cut into (0 = not scrambled). */
  segments(photoId, filename, hash) {
    const pid = Number(photoId);
    if (pid < 220980) return 0;
    if (pid < 268850) return 10;
    const mod = pid < 421926 ? 10 : 8;
    return (hash.charCodeAt(hash.length - 1) % mod) * 2 + 2;
  },

  async chapter(id, chapterId) {
    const pid = String(chapterId && chapterId !== '_' ? chapterId : id).replace(/^jm/i, '');
    const d = await this.api('/chapter', { id: pid });
    const images = (d && d.images) || [];
    if (!images.length) throw Park.error('NOT_FOUND', '章节没有图片');
    const names = images.map((name) => name.replace(/\.[^.]+$/, ''));
    const hashes = await Park.crypto.md5Hex(names.map((n) => `${pid}${n}`));
    return {
      pages: images.map((name, i) => {
        const n = name.toLowerCase().endsWith('.gif') ? 0 : this.segments(pid, names[i], hashes[i]);
        const page = { url: `${this.imageHost}/media/photos/${pid}/${name}` };
        if (n > 1) page.transform = { type: 'unscramble-strips', segments: n };
        return page;
      }),
    };
  },
});

// 更新订阅维度由本站插件声明，保留原有浏览入口。
Park.enableUpdateSubscriptions(Park.__pending, {"dimensions":[{"key":"search","label":"搜索关键词","hint":"输入作品、作者或话题关键词"},{"key":"filter","label":"标签或作者筛选","hint":"从详情页标签菜单添加"},{"key":"work","label":"作品连载","hint":"作品编号或详情链接"}],"searchFilters":{"sort":"mr"}});
