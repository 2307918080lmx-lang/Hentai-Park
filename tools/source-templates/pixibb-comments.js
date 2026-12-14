  async function pixiComments(source, value, req = {}) {
    const post = await htmlPost(source, value);
    const page = pageNumber(req.page);
    const permalink = new URL(post.link);
    if (page > 1) permalink.pathname = permalink.pathname.replace(/\/?$/, '/') + 'comment-page-' + page + '/';
    const {doc} = await pixiDocument(source, permalink.href);
    const items = [];
    for (const row of doc.querySelectorAll('#comments li[id^="comment-"]')) {
      const id = /^comment-(\d+)$/.exec(row.getAttribute('id'))?.[1];
      const comment = row.querySelector('.comment-body');
      const content = comment?.querySelector('.comment-content');
      if (!id || !content) continue;
      const reply = comment.querySelector('[data-commentid]');
      const parent = row.parentElement?.closest('li[id^="comment-"]');
      const parentId = parent?.getAttribute('id')?.slice(8) || undefined;
      if (parentId !== (req.parentId ? String(req.parentId) : undefined)) continue;
      const body = Park.comments.html(content.innerHTML, post.link);
      if (body.length) items.push({id, parentId, body, author: {name:
        Park.html.text(comment.querySelector('.comment-author .fn')) || reply?.getAttribute('data-replyto') || ''},
        date: comment.querySelector('time')?.getAttribute('datetime') || undefined});
    }
    return {items, hasNext: !!doc.querySelector('#comments a.next.page-numbers[href]')};
  }
