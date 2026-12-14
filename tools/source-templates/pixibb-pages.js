  const pixiContentOrigin = 'https://sexy.pixibb.com';
  const pixiCosplayOrigin = 'https://cosplay.pixibb.com';

  function pixiWorkSlug(href, base) {
    if (!href) return '';
    try {
      const link = new URL(href, base);
      if (![pixiContentOrigin, pixiCosplayOrigin].includes(link.origin) || link.username || link.password) return '';
      const match = /^\/([^/]+)\/?$/.exec(link.pathname);
      return match ? link.hostname + '/' + idValue(match[1]) : '';
    } catch (_) { return ''; }
  }

  async function pixiDocument(source, url) {
    const response = await source.http.get(url);
    if (response.status === 404 || response.status === 410) throw Park.error('NOT_FOUND', '图集不存在');
    source.http.ensureOk(response);
    return {doc: Park.html.parse(response.body), url: response.url || url};
  }

  // Both a card slug and a saved numeric ID resolve to the same WordPress post.
  async function pixiLoadPost(source, value) {
    const workKey = String(value);
    const qualified = /^(sexy|cosplay)\.pixibb\.com\/([^/]+)$/.exec(workKey);
    const cosplayID = /^cosplay-([1-9]\d{0,14})$/.exec(workKey);
    const origin = qualified?.[1] === 'cosplay' || cosplayID ? pixiCosplayOrigin : pixiContentOrigin;
    const id = idValue(qualified?.[2] || cosplayID?.[1] || workKey);
    const numeric = !qualified && /^[1-9]\d{0,14}$/.test(id);
    const cached = numeric ? cache.get(workKey) : [...cache.values()].find(entry =>
      entry.post.workSlug === new URL(origin).hostname + '/' + id);
    let post = cached && Date.now() - cached.time < 5 * 60 * 1000 ? cached.post : null;
    if (!post) {
      const path = numeric ? '/?p=' + id : '/' + encodeURIComponent(id) + '/';
      let result;
      try { result = await pixiDocument(source, origin + path); }
      catch (error) {
        if (error.code === 'NOT_FOUND' && !qualified && !numeric) return pixiLoadPost(source, 'cosplay.pixibb.com/' + id);
        throw error;
      }
      const {doc, url} = result;
      const article = doc.querySelector('article[id^="post-"]');
      const canonical = doc.querySelector('link[rel="canonical"]')?.getAttribute('href') || url;
      const slug = pixiWorkSlug(canonical, url);
      const postID = article && /^post-([1-9]\d{0,14})$/.exec(article.getAttribute('id') || '');
      if (!postID || !slug || new URL(canonical, url).origin !== origin || numeric && postID[1] !== id) throw Park.error('NOT_FOUND', '图集不存在');
      const content = article.querySelector('.entry-content'), heading = article.querySelector('h1') || doc.querySelector('h1');
      if (!content || !heading) throw Park.error('PARSE', '图集数据格式无效');
      const taxonomy = await pixiTaxonomy(source, article, doc);
      const media = doc.querySelector('meta[property="og:image"]')?.getAttribute('content') || '';
      const width = Number(doc.querySelector('meta[property="og:image:width"]')?.getAttribute('content'));
      const height = Number(doc.querySelector('meta[property="og:image:height"]')?.getAttribute('content'));
      const media_details = Number.isSafeInteger(width) && width > 0 && Number.isSafeInteger(height) && height > 0
        ? {width, height} : undefined;
      const workID = (origin === pixiCosplayOrigin ? 'cosplay-' : '') + postID[1];
      post = {...taxonomy, id: Number(postID[1]), workID, workSlug: slug, link: new URL(canonical, url).href,
        title: {rendered: heading.innerHTML}, content: {rendered: content.innerHTML},
        date: doc.querySelector('meta[property="article:published_time"]')?.getAttribute('content') || '',
        excerpt: {rendered: doc.querySelector('meta[property="og:description"]')?.getAttribute('content') || ''},
        _embedded: {...taxonomy._embedded, 'wp:featuredmedia': [{source_url: media, media_details}]}};
      cache.delete(workID);
      cache.set(workID, {post, time: Date.now()});
      while (cache.size > 40) cache.delete(cache.keys().next().value);
    }
    return post;
  }

  async function htmlPost(source, value) {
    const post = await pixiLoadPost(source, value);
    if (!allowed(source, post)) throw Park.error('BLOCKED', '此图集已被站点的筛选规则屏蔽');
    if (!item(post)) throw Park.error('NOT_FOUND', '此图集没有可用图片');
    return post;
  }

  function pixiCardSlugs(doc, url) {
    const slugs = new Set();
    for (const link of doc.querySelectorAll(SITE.popularSelector)) {
      const slug = pixiWorkSlug(link.getAttribute('href'), url);
      if (slug) slugs.add(slug);
    }
    return [...slugs];
  }

  async function pixiItems(source, slugs, filters, limit = slugs.length) {
    const entries = [];
    for (let start = 0; start < slugs.length && entries.length < limit; start += 3) {
      const batch = await Promise.all(slugs.slice(start, start + 3).map(async slug => {
        try {
          const post = await pixiLoadPost(source, slug);
          const entry = allowed(source, post, filters) && item(post);
          return entry || null;
        } catch (error) {
          if (error.code === 'NOT_FOUND') return null;
          throw error;
        }
      }));
      entries.push(...batch.filter(Boolean));
    }
    return entries;
  }

  async function pixiListing(source, req, filters, keyword) {
    const page = pageNumber(req.page);
    const archive = await pixiArchive(source, filters);
    const listing = new URL(archive || SITE.home);
    if (/^\/(?:home[12]\/?)?$/.test(listing.pathname)) listing.pathname = keyword ? '/' : '/albums/';
    if (page > 1) listing.pathname = listing.pathname.replace(/\/?$/, '/') + 'page/' + page + '/';
    if (keyword) listing.searchParams.set('s', keyword);
    let result;
    try { result = await pixiDocument(source, listing.href); }
    catch (error) {
      if (page > 1 && error.code === 'NOT_FOUND') return {items: [], page, hasNext: false};
      throw error;
    }
    const {doc, url} = result, slugs = pixiCardSlugs(doc, url);
    if (!slugs.length && !doc.querySelector('body.search-no-results,.no-results')) {
      throw Park.error('PARSE', '图集数据格式无效');
    }
    return {items: await pixiItems(source, slugs, filters), page, hasNext: !!doc.querySelector('a.next[href],a[rel="next"][href]')};
  }

  async function htmlFeed(source, key, req) {
    const filters = req.options || {};
    if (key === 'latest') return pixiListing(source, req, filters, '');
    if (key !== 'recommend') throw Park.error('CONFIG', '未知图片列表');
    const page = pageNumber(req.page);
    const {doc, url} = await pixiDocument(source, SITE.home + SITE.popular);
    const slugs = pixiCardSlugs(doc, url);
    if (!slugs.length) throw Park.error('PARSE', '未找到图片推荐或热门列表');
    const pageSize = 6, start = (page - 1) * pageSize;
    const entries = await pixiItems(source, slugs, filters, start + pageSize + 1);
    return {items: entries.slice(start, start + pageSize), page, hasNext: entries.length > start + pageSize};
  }

  async function htmlSearch(source, req) {
    return pixiListing(source, req, req.filters || {}, String(req.keyword || '').trim());
  }

  async function htmlRandom(source) {
    const {doc, url} = await pixiDocument(source, SITE.home + '/albums/');
    const pageNumbers = [...doc.querySelectorAll('a.page-numbers[href]')].map(link =>
      Number(/\/page\/(\d+)\/?$/.exec(new URL(link.getAttribute('href'), url).pathname)?.[1]) || 1);
    const page = 1 + Math.floor(Math.random() * Math.max(1, ...pageNumbers));
    const archive = page === 1 ? {doc, url} : await pixiDocument(source, SITE.home + '/albums/page/' + page + '/');
    const slugs = pixiCardSlugs(archive.doc, archive.url);
    while (slugs.length) {
      const index = Math.floor(Math.random() * slugs.length), slug = slugs.splice(index, 1)[0];
      const [entry] = await pixiItems(source, [slug], {});
      if (entry) return entry.id;
    }
    throw Park.error('NOT_FOUND', '没有可用图集');
  }
