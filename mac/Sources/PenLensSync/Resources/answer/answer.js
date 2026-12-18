(function () {
  "use strict";
  var source = String(window.ANSWER || "");
  var root = document.getElementById("answer");
  var bridge = window.PenLens;

  var maths = [];
  var OPEN = "", CLOSE = "";
  var pattern = new RegExp(
    "(```[\\s\\S]*?(?:```|$)|~~~[\\s\\S]*?(?:~~~|$)|`[^`\\n]+`)" +
    "|\\$\\$([\\s\\S]+?)\\$\\$" +
    "|\\\\\\[([\\s\\S]+?)\\\\\\]" +
    "|\\\\\\(([\\s\\S]+?)\\\\\\)" +
    "|(?<![\\\\$\\w])\\$(?![\\s$])((?:\\\\.|[^$\\\\\\n])+?)(?<!\\s)\\$(?![\\w$])",
    "g");
  var text = source.replace(pattern, function (whole, code, dollars, bracket, paren, inline) {
    if (code) return whole;
    var tex = dollars || bracket || paren || inline;
    maths.push({ raw: whole, tex: tex, display: !!(dollars || bracket) });
    return OPEN + (maths.length - 1) + CLOSE;
  });

  var md = window.markdownit({ html: false, linkify: true, breaks: true, typographer: false });
  md.linkify.set({ fuzzyLink: false, fuzzyEmail: false });

  var utils = md.utils;
  function cjk(c) {
    return (c >= 0x1100 && c <= 0x11FF) || (c >= 0x2E80 && c <= 0x9FFF) || (c >= 0xA960 && c <= 0xA97F) ||
      (c >= 0xAC00 && c <= 0xD7FF) || (c >= 0xF900 && c <= 0xFAFF) || (c >= 0xFE30 && c <= 0xFE4F) ||
      (c >= 0xFF00 && c <= 0xFFEF) || (c >= 0x20000 && c <= 0x3FFFF);
  }
  function pointBefore(src, pos) {
    if (pos <= 0) return 0x20;
    var low = src.charCodeAt(pos - 1);
    if (low >= 0xDC00 && low <= 0xDFFF && pos >= 2) {
      var high = src.charCodeAt(pos - 2);
      if (high >= 0xD800 && high <= 0xDBFF) return (high - 0xD800) * 0x400 + (low - 0xDC00) + 0x10000;
    }
    return low;
  }
  md.inline.State.prototype.scanDelims = function (start, canSplitWord) {
    var max = this.posMax, marker = this.src.charCodeAt(start);
    var last = pointBefore(this.src, start);
    var pos = start;
    while (pos < max && this.src.charCodeAt(pos) === marker) pos++;
    var next = pos < max ? this.src.codePointAt(pos) : 0x20;
    var lastPunct = utils.isMdAsciiPunct(last) || utils.isPunctCharCode(last);
    var nextPunct = utils.isMdAsciiPunct(next) || utils.isPunctCharCode(next);
    var lastSpace = utils.isWhiteSpace(last), nextSpace = utils.isWhiteSpace(next);
    var left = !nextSpace && (!nextPunct || lastSpace || lastPunct || cjk(last));
    var right = !lastSpace && (!lastPunct || nextSpace || nextPunct || cjk(next));
    return {
      can_open: left && (canSplitWord || !right || lastPunct),
      can_close: right && (canSplitWord || !left || nextPunct),
      length: pos - start
    };
  };
  function original(value) {
    return value.replace(/(\d+)/g, function (whole, id) { return maths[id] ? maths[id].raw : whole; });
  }
  ["code_inline", "code_block"].forEach(function (name) {
    var render = md.renderer.rules[name];
    md.renderer.rules[name] = function (tokens, idx, options, env, self) {
      tokens[idx].content = original(tokens[idx].content);
      return render(tokens, idx, options, env, self);
    };
  });
  var pictures = [];
  var fence = md.renderer.rules.fence;
  md.renderer.rules.fence = function (tokens, idx, options, env, self) {
    var token = tokens[idx];
    var lang = (token.info || "").trim().split(/\s+/)[0].toLowerCase();
    token.content = original(token.content);
    var code = fence(tokens, idx, options, env, self);
    if (lang !== "mermaid" && lang !== "svg") return code;
    var id = pictures.push({ kind: lang, source: token.content }) - 1;
    return '<div class="viz loading" data-picture="' + id + '">그림 그리는 중</div>' +
      '<details><summary>원문 코드</summary>' + code + '</details>';
  };
  md.renderer.rules.image = function (tokens, idx, options, env, self) {
    var token = tokens[idx], url = token.attrGet("src") || "";
    var alt = self.renderInlineAsText(token.children || [], options, env) || "이미지";
    if (!/^https:\/\//i.test(url) && !/^data:image\/(?:png|jpeg|gif|webp);base64,/i.test(url)) return utils.escapeHtml(alt);
    var id = pictures.push({ kind: "image", source: url, alt: alt }) - 1;
    return '<span class="viz" data-picture="' + id + '"></span>';
  };
  md.renderer.rules.table_open = function () { return '<div class="table"><table>\n'; };
  md.renderer.rules.table_close = function () { return "</table></div>\n"; };

  var sources = new Map();
  source.replace(/［(\d+)］[^\n]*\n(https:\/\/[^\s<>]+)/g, function (_, index, value) {
    try {
      var url = new URL(value);
      if (!url.username && !url.password) sources.set(index, utils.escapeHtml(url.href));
    } catch (_) { return; }
  });
  md.renderer.rules.text = function (tokens, idx) {
    return utils.escapeHtml(tokens[idx].content).replace(/(\d+)/g, function (whole, index) {
      var item = maths[+index];
      if (!item) return whole;
      try {
        var written = item.display ? "$$" + item.tex + "$$" : "$" + item.tex + "$";
        return '<span class="math" data-tex="' + utils.escapeHtml(written) + '">' + katex.renderToString(item.tex, {
          displayMode: item.display, throwOnError: false, output: "html", strict: "ignore", trust: false
        }) + "</span>";
      } catch (e) {
        var raw = item.display ? "$$" + item.tex + "$$" : "$" + item.tex + "$";
        return '<span class="math-error">' + md.utils.escapeHtml(raw) + "</span>";
      }
    });
  };
  root.innerHTML = md.render(text);
  if (sources.size) {
    var walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT), nodes = [], node;
    while ((node = walker.nextNode())) {
      if (node.data.includes("［") && !node.parentElement.closest("pre, code, a, .katex")) nodes.push(node);
    }
    nodes.forEach(function (node) {
      var span = document.createElement("span");
      span.innerHTML = utils.escapeHtml(node.data).replace(/［(\d+)］/g, function (mark, index) {
        return sources.has(index) ? '<a href="' + sources.get(index) + '">' + mark + '</a>' : mark;
      });
      node.replaceWith(span);
    });
  }

  function button(label, click) {
    var b = document.createElement("button");
    b.type = "button"; b.textContent = label; b.onclick = click;
    return b;
  }
  root.querySelectorAll("pre > code").forEach(function (code) {
    var pre = code.parentElement, bar = document.createElement("div");
    bar.className = "code-actions";
    var wrap = button("줄바꿈", function () {
      wrap.setAttribute("aria-pressed", String(pre.classList.toggle("wrapped")));
      report();
    });
    wrap.setAttribute("aria-pressed", "false");
    bar.appendChild(wrap);
    if (bridge && bridge.copyCode) bar.appendChild(button("코드 복사", function () { bridge.copyCode(code.textContent); }));
    pre.before(bar);
  });

  window.penlensSelection = function () {
    var sel = window.getSelection();
    if (!sel || !sel.rangeCount || sel.isCollapsed) return "";
    var range = sel.getRangeAt(0).cloneRange();
    function mathOf(node) {
      var el = node && (node.nodeType === 1 ? node : node.parentElement);
      return el ? el.closest(".math") : null;
    }
    var first = mathOf(range.startContainer), last = mathOf(range.endContainer);
    if (first) range.setStartBefore(first);
    if (last) range.setEndAfter(last);
    var box = document.createElement("div");
    box.appendChild(range.cloneContents());
    box.querySelectorAll(".math").forEach(function (m) {
      var tex = m.getAttribute("data-tex") || m.textContent;
      m.replaceWith(document.createTextNode(m.querySelector(".katex-display") ? "\n" + tex + "\n" : tex));
    });
    box.querySelectorAll(".code-actions").forEach(function (b) { b.remove(); });
    box.style.cssText = "position:fixed;left:-100000px;top:0;width:" + root.clientWidth + "px;white-space:normal";
    document.body.appendChild(box);
    var picked = box.innerText;
    box.remove();
    return picked.replace(/\n{3,}/g, "\n\n").trim();
  };
  window.penlensClearSelection = function () {
    var sel = window.getSelection();
    if (sel) sel.removeAllRanges();
  };

  var last = 0;
  var tables = root.querySelectorAll(".table");
  function report() {
    for (var t = 0; t < tables.length; t++) {
      var box = tables[t];
      box.classList.toggle("more", box.scrollWidth - box.clientWidth - box.scrollLeft > 2);
    }
    var height = Math.ceil(root.getBoundingClientRect().height);
    if (bridge && height !== last) { last = height; bridge.height(height); }
  }
  for (var w = 0; w < tables.length; w++) tables[w].addEventListener("scroll", report, { passive: true });
  if (window.ResizeObserver) new ResizeObserver(report).observe(root);
  if (document.fonts && document.fonts.ready) document.fonts.ready.then(report);
  report();

  function fail(box, kind, why) {
    var note = document.createElement("div");
    note.className = "viz-fail";
    note.textContent = (kind === "svg" ? "그림을" : "도표를") + " 그리지 못해 원문을 보여 드려요." + (why ? " (" + why + ")" : "");
    box.nextElementSibling.open = true;
    box.replaceWith(note);
    report();
  }

  function svgMarkup(markup) {
    var doc = new DOMParser().parseFromString(markup.trim(), "image/svg+xml");
    var svg = doc.documentElement;
    if (!svg || svg.localName !== "svg" || doc.getElementsByTagName("parsererror").length) return null;
    if (!svg.getAttribute("xmlns")) svg.setAttribute("xmlns", "http://www.w3.org/2000/svg");
    return new XMLSerializer().serializeToString(svg);
  }

  function intended(markup) {
    var svg = new DOMParser().parseFromString(markup, "image/svg+xml").documentElement;
    var width = /^\s*([\d.]+)\s*(px)?\s*$/.exec(svg.getAttribute("width") || "");
    if (width) return +width[1];
    var max = /max-width:\s*([\d.]+)px/.exec(svg.getAttribute("style") || "");
    if (max) return +max[1];
    var box = (svg.getAttribute("viewBox") || "").trim().split(/[\s,]+/);
    return box.length === 4 && +box[2] > 0 ? +box[2] : 0;
  }

  function show(box, url, width, alt) {
    var id = Number(box.dataset.picture);
    var img = new Image();
    img.alt = alt || "AI가 그린 그림";
    img.style.width = width ? "min(100%, " + Math.max(240, Math.round(width)) + "px)" : "auto";
    img.onload = report;
    img.onerror = function () { imageFailure(box); };
    img.src = url;
    var large = button("", function () { if (bridge) bridge.zoom(id, img.src); });
    large.className = "picture-zoom";
    large.setAttribute("aria-label", img.alt + " 크게 보기");
    var hint = document.createElement("span");
    hint.className = "viz-hint"; hint.textContent = "눌러서 크게 보기";
    large.append(img, hint);
    box.className = "viz"; box.replaceChildren(large);
    report();
  }
  function showSvg(box, markup) {
    show(box, "data:image/svg+xml;charset=utf-8," + encodeURIComponent(markup), intended(markup));
  }
  function imageFailure(box) {
    var p = pictures[Number(box.dataset.picture)];
    box.textContent = "이미지를 표시하지 못했어요. ";
    if (/^https:\/\//i.test(p.source)) {
      var link = document.createElement("a");
      link.href = p.source; link.textContent = "원본 열기"; box.appendChild(link);
    }
    report();
  }
  var boxes = root.querySelectorAll("[data-picture]");
  window.answerImageLoaded = function (id, url) {
    var box = root.querySelector('[data-picture="' + id + '"]');
    if (box && url) show(box, url, 0, pictures[id].alt);
    else if (box) imageFailure(box);
  };
  window.copyAnswerPicture = function (id) {
    var img = root.querySelector('[data-picture="' + id + '"] img');
    if (!img || !img.naturalWidth) return;
    var scale = Math.min(img.src.startsWith("data:image/svg+xml") ? 2 : 1,
      4096 / Math.max(img.naturalWidth, img.naturalHeight));
    var canvas = document.createElement("canvas");
    canvas.width = Math.max(1, Math.round(img.naturalWidth * scale));
    canvas.height = Math.max(1, Math.round(img.naturalHeight * scale));
    try {
      canvas.getContext("2d").drawImage(img, 0, 0, canvas.width, canvas.height);
      bridge.copyImage(canvas.toDataURL("image/png").split(",")[1]);
    } catch (_) { bridge.copyImage(""); }
  };
  var diagrams = [];
  boxes.forEach(function (box) {
    var id = Number(box.dataset.picture), picture = pictures[id];
    if (picture.kind === "image") {
      if (picture.source.startsWith("data:")) show(box, picture.source, 0, picture.alt);
      else {
        var load = button(picture.alt + " · 이미지 보기", function () {
          load.disabled = true; load.textContent = "이미지 불러오는 중";
          if (bridge && bridge.loadImage) bridge.loadImage(id, picture.source);
          else imageFailure(box);
        });
        box.appendChild(load);
      }
    } else if (picture.kind === "svg") {
      var markup = svgMarkup(picture.source);
      if (!markup) { fail(box, "svg", "SVG 형식 오류"); return; }
      showSvg(box, markup);
    } else {
      diagrams.push({ box: box, source: picture.source });
    }
  });

  if (diagrams.length) {
    var script = document.createElement("script");
    script.src = "mermaid.min.js";
    script.onerror = function () { diagrams.forEach(function (d) { fail(d.box, "mermaid", "도표 도구를 읽지 못함"); }); };
    script.onload = function () {
      var styles = getComputedStyle(document.documentElement);
      window.mermaid.initialize({
        startOnLoad: false, securityLevel: "strict", theme: "neutral", htmlLabels: false, suppressErrorRendering: true,
        flowchart: { htmlLabels: false }, fontFamily: "sans-serif",
        themeVariables: { primaryTextColor: styles.getPropertyValue("--ink").trim() || "#202431" }
      });
      diagrams.reduce(function (chain, d, i) {
        return chain.then(function () {
          var id = "penlens-diagram-" + i;
          function tidy() {
            [id, "d" + id, "i" + id].forEach(function (name) {
              var left = document.getElementById(name);
              if (left && !root.contains(left)) left.remove();
            });
          }
          return window.mermaid.render(id, d.source).then(function (out) {
            tidy();
            var markup = svgMarkup(out.svg);
            if (markup) showSvg(d.box, markup); else fail(d.box, "mermaid", "");
          }, function (error) {
            tidy();
            fail(d.box, "mermaid", String((error && error.message) || error).split("\n")[0].slice(0, 80));
          });
        });
      }, Promise.resolve());
    };
    document.head.appendChild(script);
  }
})();
