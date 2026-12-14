  // 映射经公开分类归档及其规范跳转确认。两个主分类使用独立首页。
  const pixiCategories = [
    {id: 10, slug: 'cosplay', name: 'Cosplay', archive: 'https://cosplay.pixibb.com/home2/'},
    {id: 112, slug: 'sexy-girls', name: 'Sexy Girls', archive: 'https://sexy.pixibb.com/home1/'},
    {id: 74, slug: 'anime', name: 'Anime'},
    {id: 209, slug: 'toon-girls', name: 'Toon Girls'},
    {id: 24, slug: 'ai-lookbook', name: 'AI Lookbook'},
    {id: 119, slug: 'almost-real', name: 'Almost Real'},
  ];
  const pixiKnownTags = new Map([
    ['aigirl', 3535], ['ai-enhanced', 3881], ['sexy-cosplay', 446], ['sexy-girl', 487],
    ['sexy-girls', 162], ['patreon', 455],
  ]);
  const pixiTagCache = new Map();
  function pixiSlug(value) {
    if (typeof value !== 'string' || value.length > 240 || !/^(?:[a-z0-9_-]|%[a-f0-9]{2})+$/i.test(value)) return false;
    try { return /^[\p{L}\p{N}_-]+$/u.test(decodeURIComponent(value)); } catch (_) { return false; }
  }

  function htmlCategoryOptions() {
    return [{value: '', label: '全部'}, ...pixiCategories.filter(term => SITE.categories.includes(term.id))
      .map(term => ({value: String(term.id), label: term.name}))];
  }

  async function pixiTagId(source, slug) {
    if (!pixiSlug(slug)) throw Park.error('PARSE', '标签数据格式无效');
    const known = pixiKnownTags.get(slug) || pixiTagCache.get(slug);
    if (known) return known;
    const response = source.http.ensureOk(await source.http.get(SITE.home + '/tag/' + slug + '/'));
    const doc = Park.html.parse(response.body);
    const classes = (doc.querySelector('body')?.getAttribute('class') || '').split(/\s+/);
    const canonical = doc.querySelector('link[rel="canonical"]')?.getAttribute('href');
    if (!canonical || decodeURI(new URL(canonical, SITE.home).href) !== decodeURI(SITE.home + '/tag/' + slug + '/')) {
      throw Park.error('PARSE', '标签数据格式无效');
    }
    // HTML 中公开的 alternate 标识可区分纯数字 slug 与 taxonomy ID。
    const alternate = doc.querySelector('link[rel="alternate"][type="application/json"]')?.getAttribute('href') || '';
    const archiveId = /\/wp-json\/wp\/v2\/tags\/([1-9]\d{0,9})\/?$/.exec(alternate)?.[1];
    const id = archiveId ? 'tag-' + archiveId : classes.find(c => /^tag-[1-9]\d{0,9}$/.test(c) && c !== 'tag-' + slug);
    if (!id || !classes.includes(id) || !classes.includes('tag')) throw Park.error('PARSE', '标签数据格式无效');
    const value = Number(id.slice(4));
    pixiTagCache.set(slug, value);
    if (pixiTagCache.size > 512) pixiTagCache.delete(pixiTagCache.keys().next().value);
    return value;
  }

  async function pixiTaxonomy(source, article) {
    const classes = (article.getAttribute('class') || '').split(/\s+/);
    const categories = pixiCategories.filter(term => classes.includes('category-' + term.slug))
      .map(({id, slug, name}) => ({id, slug, name, taxonomy: 'category'}));
    const labels = new Map();
    for (const link of article.querySelectorAll('.tags a[href*="/tag/"]')) {
      const raw = link.getAttribute('href');
      let url;
      try { url = new URL(raw, SITE.home); } catch (_) { continue; }
      const match = /^\/tag\/([^/]+)\/$/.exec(url.pathname);
      if (url.origin === SITE.home && match && pixiSlug(match[1])) labels.set(match[1].toLowerCase(), Park.html.text(link));
    }
    const tags = [];
    // 依据文章的全部标签执行排除，不依赖主题展示了哪些标签链接。
    const slugs = new Set(labels.keys());
    const linkedClasses = new Set([...slugs].map(slug => 'tag-' + slug.replace(/%[a-f0-9]{2}/gi, '')));
    for (const field of classes) {
      if (field.startsWith('tag-') && !linkedClasses.has(field)) slugs.add(field.slice(4));
    }
    for (const slug of slugs) {
      tags.push({id: await pixiTagId(source, slug), slug, name: labels.get(slug) || slug, taxonomy: 'post_tag'});
    }
    return {categories: categories.map(t => t.id), tags: tags.map(t => t.id),
      _embedded: {'wp:term': [categories, tags]}};
  }

  async function pixiArchive(source, filters = {}) {
    const tag = Number(numberFilter(filters.tag)), category = Number(numberFilter(filters.category));
    if (tag) {
      const slug = filters.tagSlug || [...pixiKnownTags, ...pixiTagCache].find(([, id]) => id === tag)?.[0];
      if (slug && pixiSlug(slug) && await pixiTagId(source, slug) === tag) return SITE.home + '/tag/' + slug + '/';
    }
    return pixiCategories.find(term => term.id === category)?.archive || '';
  }
