(function (qs, rid, html) {
  // Выполняется внутри страницы royaleapi.com (она уже прошла защиту сайта): все запросы идут одновременно.
  var sel = 'a[href^="/player/"]';
  function tagOf(a) {
    var m = (a.getAttribute('href') || '').match(/^\/player\/([0-9A-Z]{3,12})(?:[\/?#]|$)/);
    return m ? m[1] : null;
  }
  function distinctTags(el) {
    var t = {}, n = 0;
    [].slice.call(el.querySelectorAll(sel)).forEach(function (x) {
      var k = tagOf(x);
      if (k && !t[k]) { t[k] = 1; n++; }
    });
    return n;
  }
  function parse(html) {
    var d = new DOMParser().parseFromString(html, 'text/html');
    var links = [].slice.call(d.querySelectorAll(sel)).filter(function (a) { return tagOf(a); });
    var names = {}, order = [], first = {};
    links.forEach(function (a) {
      var t = tagOf(a);
      if (!first[t]) { first[t] = a; order.push(t); }
      var s = (a.textContent || '').replace(/\s+/g, ' ').trim();
      if (!names[t] && s) names[t] = s;
    });
    return order.map(function (t) {
      var row = first[t];
      while (row.parentElement && row.parentElement !== d.body && distinctTags(row.parentElement) <= 1) row = row.parentElement;
      var clan = row.querySelector('a[href^="/clan/"]');
      var txt = row.textContent || '';
      var name = (names[t] || '').replace('#' + t, '').replace(/\s*Banned\s*$/i, '').trim();
      return {
        n: name, t: t,
        c: clan ? (clan.textContent || '').replace(/\s+/g, ' ').trim() : '',
        b: /\bBanned\b/i.test(txt)
      };
    });
  }
  // Приложение само скачало страницу (быстрый путь без окна): только разбираем её
  if (html != null) return parse(html);
  // Каждый ответ отдаём приложению сразу, как только он пришёл (чтобы не ждать самый медленный запрос)
  Promise.all(qs.map(function (q, i) {
    return fetch('/player/search/results?q=' + encodeURIComponent(q), { credentials: 'include' })
      .then(function (r) { return r.text(); })
      .then(parse)
      .catch(function () { return null; })
      .then(function (res) {
        try { EB.done(JSON.stringify({ rid: rid, i: i, r: res })); } catch (e) {}
        return res;
      });
  })).then(function (res) { EB.done(JSON.stringify({ rid: rid, done: true, all: res })); })
    .catch(function () { EB.done(JSON.stringify({ rid: rid, done: true, all: null })); });
})
