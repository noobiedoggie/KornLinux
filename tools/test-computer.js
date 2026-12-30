// Vérifie que les sites voient un ordinateur : un Chromium réglé comme celui d'Android, avec ou sans app/…/raw/computer.js.
// node tools/test-computer.js   (il faut Playwright et son Chromium)
const {chromium} = require('playwright'), fs = require('fs'), http = require('http'), path = require('path');
const file = path.join(__dirname, '../app/src/main/res/raw/computer.js');
const script = fs.readFileSync(file, 'utf8').replaceAll('SCALE', '0.703').replaceAll('WIDTH', '1920').replaceAll('HEIGHT', '1080');
const AGENT = 'Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36';

const style = `@media (pointer: coarse){#a{color:rgb(1,0,0)}} @media (hover:hover) and (pointer:fine){#a{color:rgb(0,1,0)}}
@media (max-device-width: 1024px){#b{color:rgb(1,0,0)}} @supports (display:grid){@media not all and (hover:hover){#b{color:rgb(2,0,0)}}}`;
const page = `<!doctype html><html><head><title>t</title><script>window.first = {
  touch: navigator.maxTouchPoints, start: 'ontouchstart' in window, coarse: matchMedia('(pointer: coarse)').matches};</script>
<meta name="viewport" content="width=device-width, initial-scale=1"><style>${style}</style><link rel=stylesheet href=/far.css></head>
<body><p id=a>a</p><p id=b>b</p><p id=c>c</p><p id=d>d</p><iframe src="/frame"></iframe></body></html>`;

// Les tests que font les sites et les bibliothèques connues : vrai = téléphone reconnu.
const tests = () => {
    const css = (id, wrong) => getComputedStyle(document.getElementById(id)).color === wrong, mq = q => matchMedia(q).matches;
    const canvas = document.createElement('canvas'), gl = canvas.getContext('webgl'), info = gl && gl.getExtension('WEBGL_debug_renderer_info');
    let made = false; try { document.createEvent('TouchEvent'); made = true } catch (e) {}
    return {
        agent: /android|mobi|tablet|wv\)/i.test(navigator.userAgent), platform: !/^Linux x86_64$/.test(navigator.platform),
        points: navigator.maxTouchPoints > 0, window: 'ontouchstart' in window, document: 'ontouchstart' in document.documentElement, doc: 'ontouchstart' in document,
        event: made, turn: 'orientation' in window || 'onorientationchange' in window, coarse: mq('(pointer: coarse)'), any: mq('(any-pointer:coarse)'),
        fine: !mq('(pointer:fine)'), hover: !mq('(hover: hover)'), nohover: mq('(any-hover: none)'), bare: !mq('(hover)'),
        joined: !mq('screen and (min-width: 1024px) and (hover: hover) and (pointer: fine)'), negated: mq('not all and (pointer: fine)'),
        device: mq('only screen and (max-device-width: 1024px)'), media: matchMedia('(pointer:coarse)').media !== '(pointer: coarse)',
        width: innerWidth < 1200, screen: screen.width < 1200 || screen.width < screen.height, outer: outerWidth < innerWidth || outerHeight < innerHeight,
        angle: screen.orientation.angle !== 0 || !/landscape/.test(screen.orientation.type), chrome: !window.chrome, network: !!(navigator.connection && navigator.connection.type),
        notify: !('Notification' in window), gpu: !!info && /adreno|mali|powervr|swiftshader/i.test(gl.getParameter(info.UNMASKED_RENDERER_WEBGL)),
        styleA: css('a', 'rgb(1, 0, 0)') || !css('a', 'rgb(0, 1, 0)'), styleB: css('b', 'rgb(1, 0, 0)') || css('b', 'rgb(2, 0, 0)'), link: !css('c', 'rgb(0, 2, 0)'), inserted: !css('d', 'rgb(0, 3, 0)'),
        first: first.touch > 0 || first.start || first.coarse, native: !/native code/.test(matchMedia.toString() + '') || !/native code/.test(Object.getOwnPropertyDescriptor(Navigator.prototype, 'maxTouchPoints').get.toString()),
        frame: frames[0].navigator.maxTouchPoints > 0 || 'ontouchstart' in frames[0] || frames[0].matchMedia('(pointer: coarse)').matches || frames[0].navigator.platform !== 'Linux x86_64',
    };
};

(async () => {
    const server = http.createServer((q, r) => {
        const css = q.url === '/far.css';
        r.setHeader('content-type', css ? 'text/css' : 'text/html');
        r.end(css ? '@media (hover:none){#c{color:rgb(2,0,0)}} @media (hover:hover){#c{color:rgb(0,2,0)}}' : q.url === '/frame' ? '<!doctype html><p>f' : page);
    }).listen(0);
    // Comme Android, qui active le tactile pour tout le navigateur : « hasTouch » le remettrait après nos scripts.
    const browser = await chromium.launch({args: ['--enable-unsafe-swiftshader', '--touch-events=enabled',
        '--blink-settings=availablePointerTypes=2,primaryPointerType=2,availableHoverTypes=1,primaryHoverType=1']});
    const run = async on => {
        const context = await browser.newContext({viewport: {width: 900, height: 380}, deviceScaleFactor: 2.6, isMobile: true, userAgent: on ? AGENT : undefined});
        if (on) await context.addInitScript(script);
        const tab = await context.newPage(), errors = [];
        tab.on('pageerror', e => errors.push(String(e)));
        await tab.goto(`http://localhost:${server.address().port}/`);
        await tab.evaluate(() => { const s = document.createElement('style'); document.head.append(s); s.sheet.insertRule('@media (pointer:coarse){#d{color:rgb(3,0,0)}}'); s.sheet.insertRule('@media (pointer:fine){#d{color:rgb(0,3,0)}}') });
        await tab.waitForTimeout(500);
        const seen = await tab.evaluate(tests), size = await tab.evaluate(() => [innerWidth, innerHeight, outerWidth, outerHeight, screen.width, screen.height]);
        await context.close();
        return {phone: Object.keys(seen).filter(k => seen[k]), total: Object.keys(seen).length, size, errors};
    };
    const [before, after] = [await run(false), await run(true)];
    console.log('sans le script :', before.phone.length, 'signes de téléphone sur', before.total, before.phone.join(' '));
    console.log('avec le script :', after.phone.length, after.phone, after.size, after.errors);
    await browser.close();
    server.close();
    process.exit(after.phone.length || after.errors.length ? 1 : 0);
})();
