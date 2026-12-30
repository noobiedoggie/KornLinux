// Présente KornLinux aux sites comme l'ordinateur qu'il est. Exécuté dans chaque cadre, avant les scripts de la page.
// SCALE et WIDTH, HEIGHT viennent de BrowserTab ; tools/test-computer.js vérifie le résultat.
(function () {
    'use strict';
    var done = Symbol.for('korn-ordinateur');
    if (window[done]) return;
    Object.defineProperty(window, done, {value: true});

    function attempt(action) { try { action() } catch (e) {} }

    // Un mandataire autour de la fonction d'origine : même nom, mêmes arguments, mêmes erreurs.
    function wrap(owner, name, handler) {
        attempt(function () {
            var own = Object.getOwnPropertyDescriptor(owner, name);
            own.value = new Proxy(own.value, {apply: handler});
            Object.defineProperty(owner, name, own);
        });
    }
    function answer(owner, name, value) {
        attempt(function () {
            var own = Object.getOwnPropertyDescriptor(owner, name);
            if (!own) return;
            own.get = new Proxy(own.get, {apply: function (get, self) {
                Reflect.apply(get, self, []);       // garde l'erreur normale d'un mauvais appel
                return typeof value === 'function' ? value() : value;
            }});
            Object.defineProperty(owner, name, own);
        });
    }

    // Ni écran tactile, ni téléphone

    answer(Navigator.prototype, 'platform', 'Linux x86_64');
    answer(Navigator.prototype, 'maxTouchPoints', 0);
    [window, Window.prototype, Document.prototype, HTMLElement.prototype, window.SVGElement && SVGElement.prototype,
        window.MathMLElement && MathMLElement.prototype].forEach(function (owner) {
        if (owner) ['ontouchstart', 'ontouchmove', 'ontouchend', 'ontouchcancel', 'orientation', 'onorientationchange'].forEach(function (name) {
            if (owner === window || owner === Window.prototype || name[2] === 't') attempt(function () { delete owner[name] });
        });
    });
    wrap(Document.prototype, 'createEvent', function (create, self, args) {
        if (/^touchevents?$/i.test(args[0])) throw new DOMException("The provided event type ('" + args[0] + "') is invalid.", 'NotSupportedError');
        return Reflect.apply(create, self, args);
    });
    if (window.NetworkInformation) ['type', 'ontypechange', 'downlinkMax'].forEach(function (name) { delete NetworkInformation.prototype[name] });

    // Un écran de 1920 sur 1080, et la fenêtre de la page dedans

    [['width', WIDTH], ['height', HEIGHT], ['availWidth', WIDTH], ['availHeight', HEIGHT], ['availLeft', 0], ['availTop', 0]]
        .forEach(function (size) { answer(Screen.prototype, size[0], size[1]) });
    if (window.ScreenOrientation) {
        answer(ScreenOrientation.prototype, 'type', 'landscape-primary');
        answer(ScreenOrientation.prototype, 'angle', 0);
    }
    var bars = 87;      // onglets et adresse d'un navigateur d'ordinateur
    attempt(function () {
        var inner = Object.getOwnPropertyDescriptor(window, 'innerWidth').get, tall = Object.getOwnPropertyDescriptor(window, 'innerHeight').get;
        answer(window, 'outerWidth', function () { return window === top ? inner.call(window) : top.outerWidth });
        answer(window, 'outerHeight', function () { return window === top ? tall.call(window) + bars : top.outerHeight });
    });

    // Ce qu'un navigateur d'ordinateur a toujours, et que des sites utilisent sans vérifier

    if (!window.chrome) window.chrome = {app: {isInstalled: false}};
    if (!window.Notification && window.isSecureContext) {
        var Notification = class Notification extends EventTarget {
            constructor(title) { super(); this.title = String(title); var me = this; setTimeout(function () { me.dispatchEvent(new Event('error')) }) }
            close() {}
            static get permission() { return 'denied' }
            static requestPermission(then) { if (then) then('denied'); return Promise.resolve('denied') }
        };
        Object.defineProperty(window, 'Notification', {configurable: true, writable: true, value: Notification});
    }

    // La carte graphique : son nom trahit le téléphone, ses capacités restent les vraies
    [window.WebGLRenderingContext, window.WebGL2RenderingContext].forEach(function (type) {
        if (type) wrap(type.prototype, 'getParameter', function (get, self, args) {
            var value = Reflect.apply(get, self, args);
            if (value && args[0] === 0x9245) return 'Google Inc. (Intel)';
            if (value && args[0] === 0x9246) return 'ANGLE (Intel, Mesa Intel(R) UHD Graphics 770 (ADL-S GT1), OpenGL 4.6)';
            return value;
        });
    });

    // Souris précise et survol, dans matchMedia et dans les feuilles de style

    var FEATURE = /\(\s*(?:(any-)?(pointer|hover)\s*(?::\s*([a-z]+)\s*)?|(min-|max-)?device-(width|height)\s*:\s*([\d.]+)(px|r?em)\s*)\)/gi;
    var USEFUL = /pointer|hover|device-(width|height)/i;
    // Un même support, toujours ou jamais vrai : les « not », « and » et « , » autour gardent leur sens.
    var YES = '(min-width: 0px)', NO = '(max-width: 0px)';
    function translate(query) {
        return query.replace(FEATURE, function (all, any, input, value, bound, side, size, unit) {
            if (input) return !value || value.toLowerCase() === (input.toLowerCase() === 'hover' ? 'hover' : 'fine') ? YES : NO;
            var here = side.toLowerCase() === 'width' ? WIDTH : HEIGHT, asked = size * (unit.toLowerCase() === 'px' ? 1 : 16);
            bound = (bound || '').toLowerCase();
            return (bound === 'min-' ? here >= asked : bound === 'max-' ? here <= asked : here === asked) ? YES : NO;
        });
    }
    wrap(window, 'matchMedia', function (match, self, args) {
        var query = String(args[0]);
        if (!args.length || !USEFUL.test(query)) return Reflect.apply(match, self, args);
        var own = Reflect.apply(match, self, [query]).media, list = Reflect.apply(match, self, [translate(query)]);
        Object.defineProperty(list, 'media', {configurable: true, enumerable: true, value: own});
        return list;
    });

    function media(list) {
        attempt(function () {
            var text = list.mediaText;
            if (USEFUL.test(text)) { var now = translate(text); if (now !== text) list.mediaText = now }
        });
    }
    // Par petits morceaux entre deux images : une grande feuille ne fige pas la page.
    var waiting = [], seen = new WeakMap(), planned = false;
    var later = window.requestIdleCallback ? function (run) { requestIdleCallback(run, {timeout: 200}) } : function (run) { setTimeout(run, 16) };
    function rules(owner) {
        try { return owner.cssRules } catch (e) { return null }     // feuille d'un autre site
    }
    function add(sheet) {
        if (!sheet) return;
        media(sheet.media || {});
        var list = rules(sheet);
        if (!list || seen.get(sheet) === list.length) return;
        seen.set(sheet, list.length);
        waiting.push({list: list, at: 0});
        plan();
    }
    function plan() { if (!planned) { planned = true; later(work) } }
    function work() {
        planned = false;
        var end = performance.now() + 4;
        while (waiting.length) {
            var job = waiting[waiting.length - 1];
            if (job.at >= job.list.length) { waiting.pop(); continue }
            var rule = job.list[job.at++];
            if (rule.media) media(rule.media);
            if (rule.styleSheet) add(rule.styleSheet);
            else if (rule.cssRules && rule.cssRules.length && !(rule instanceof CSSKeyframesRule)) waiting.push({list: rule.cssRules, at: 0});
            if (performance.now() > end) return plan();
        }
    }
    function all() {
        for (var i = 0; i < document.styleSheets.length; i++) add(document.styleSheets[i]);
        (document.adoptedStyleSheets || []).forEach(add);
    }
    // Le texte ajouté par un script est traduit au passage.
    [['insertRule', 0], ['replaceSync', 0], ['replace', 0]].forEach(function (method) {
        wrap(CSSStyleSheet.prototype, method[0], function (run, self, args) {
            if (typeof args[0] === 'string' && args[0].indexOf('@media') >= 0 && USEFUL.test(args[0])) {
                args = Array.prototype.slice.call(args);
                args[0] = args[0].replace(/@media[^{]*/gi, translate);
            }
            return Reflect.apply(run, self, args);
        });
    });
    document.addEventListener('load', function (e) { if (e.target.nodeName === 'LINK') add(e.target.sheet) }, true);
    addEventListener('load', all);

    // Largeur d'ordinateur, même si la page demande celle d'un téléphone : l'échelle est fixe, donc une moitié d'écran
    // donne une moitié de largeur, comme une fenêtre de PC.

    var framed = window !== top, wanted = 'width=device-width,initial-scale=SCALE';
    function widen(meta) { if (!framed && /^viewport$/i.test(meta.name) && meta.content !== wanted) meta.content = wanted }
    function look(node) {
        if (node.nodeType !== 1) return;
        var name = node.nodeName;
        if (name === 'META') widen(node);
        else if (name === 'STYLE') add(node.sheet);
        else if (name === 'LINK') add(node.sheet);
        else if (node.firstElementChild && (name === 'HEAD' || name === 'HTML' || name === 'BODY')) node.querySelectorAll('meta,style,link').forEach(look);
    }
    var watch = new MutationObserver(function (records) {
        for (var i = 0; i < records.length; i++) {
            var record = records[i];
            if (record.type === 'attributes') widen(record.target);
            else {
                if (record.target.nodeName === 'STYLE') add(record.target.sheet);
                for (var j = 0; j < record.addedNodes.length; j++) look(record.addedNodes[j]);
            }
        }
    });
    if (document.documentElement) look(document.documentElement);
    watch.observe(document, {childList: true, subtree: true});
    addEventListener('DOMContentLoaded', function () {
        watch.disconnect();
        all();
        if (!document.head) return;
        document.querySelectorAll('meta').forEach(widen);
        if (!framed && !document.querySelector('meta[name=viewport i]')) {
            var meta = document.createElement('meta');
            meta.name = 'viewport';
            meta.content = wanted;
            document.head.appendChild(meta);
        }
        // Ensuite, seul l'en-tête compte : surveiller toute la page la ralentirait.
        watch.observe(document.head, {childList: true, subtree: true, attributeFilter: ['content']});
    });
})()
