// Pass the Field Guide URL (including /field-guide/) or an exported standalone HTML file.
const assert = require('node:assert/strict');
const { resolve } = require('node:path');
const { pathToFileURL } = require('node:url');
const { chromium } = require('playwright');

const names = ['north','northeast','east','southeast','south','southwest','west','northwest'];
const instruments = [
  ['chime', [1,2,3]],
  ['harp', [1,2,3,4]],
  ['bell', [1,2,2.76,5.4]]
];

async function walk(browser, url, touch) {
  const page = await browser.newPage(touch ? {viewport:{width:390,height:844}, isMobile:true, hasTouch:true} : {});
  const errors = [];
  page.on('pageerror', e => errors.push(e.message));
  await page.addInitScript(() => {
    window.tones = [];
    const start = OscillatorNode.prototype.start;
    OscillatorNode.prototype.start = function(...args) {
      window.tones.push(this.frequency.value);
      return start.apply(this,args);
    };
  });
  await page.goto(url);
  const key = url.startsWith('file:') ? 'icfg' : 'infinitycraft.field-guide.v1';
  const tap = locator => touch ? locator.tap() : locator.click();
  const tones = () => page.evaluate(() => window.tones.splice(0));
  const stone = (panel,dir) => page.locator('#ptCompass_'+panel).getByRole('button',{name:'Visit '+names[dir]+' stone',exact:true});
  const tab = name => tap(page.getByRole('tab',{name,exact:true}));
  for (let bearing = 0; bearing < 8; bearing++) {
    const [role, harmonics] = instruments[bearing%3];
    const recall = (bearing+4)%8;
    const mark = {ver:1, bearing, score:{ver:1, chart:'moon', col:1, role, note:bearing === 0 ? 'moon' : 'kite'}};
    await page.evaluate(([key,mark,sound])=>localStorage.setItem(key,JSON.stringify({postmark:mark,sound})),[key,mark,!touch]);
    await page.reload();
    await tab('Postcard Pairs');
    assert(await stone('p',bearing).isDisabled());
    await tap(page.locator('#ptChart_p'));
    await tap(stone('p',recall));
    assert.match(await page.locator('#ptStatus_p').textContent(),/stone is quiet/);
    assert.deepEqual(await tones(),[]);
    const checkNote = async frequency => {
      const heard = (await tones()).sort((a,b)=>a-b);
      assert.equal(heard.length,touch ? 0 : harmonics.length);
      heard.forEach((value,i) => assert(Math.abs(value - frequency * harmonics[i] / (role==='harp'?4:1)) < 2));
    };
    await tap(stone('p',bearing));
    await checkNote(bearing===0 ? 1318.51 : 1046.50);
    await tab('Guide');
    assert((await page.locator('#ptStatus_g').textContent()).includes('Recall · Visit the '+names[recall]));
    await tap(stone('g',bearing));
    assert.deepEqual(await tones(),[]);
    await tap(stone('g',recall));
    await checkNote(1318.51);
    assert((await page.locator('#ptStatus_g').textContent()).includes('Postmark delivered'));
    assert.equal(await page.locator('#ptFig_g [data-delivered]').count(),1);
    assert(await stone('g',recall).isDisabled());
    const sun = (bearing+2)%8, tide = (bearing+6)%8;
    for (const [choice,flower] of [[sun,'Sun'],[tide,'Tide']]) {
      if (choice === tide) {
        await tap(page.locator('#ptChart_g'));
        assert.equal(await page.locator('[data-rosette]').count(),0);
        await tap(stone('g',tide));
        assert.deepEqual(await tones(),[], 'A new chart closes both crosswinds');
        await tap(stone('g',bearing));
        await checkNote(bearing===0 ? 1318.51 : 1046.50);
        await tap(stone('g',recall));
        await checkNote(1318.51);
      }
      await tab('Postcard Pairs');
      const hint = await page.locator('#ptStatus_p').textContent();
      assert(hint.includes(names[sun]+' for Sun') && hint.includes(names[tide]+' for Tide'));
      assert.equal(await page.locator('#ptCompass_p [data-stone]:enabled').count(),2);
      await tap(stone('p',choice));
      await checkNote(flower==='Sun' || bearing===0 ? 1318.51 : 1046.50);
      for (const panel of ['p','g']) {
        const rosette = page.locator('#ptFig_'+panel+' [data-rosette="'+flower+'"]');
        assert.equal(await rosette.locator('g[transform^="rotate"]').count(),flower==='Sun' ? 4 : 3);
        assert.equal(await page.locator('#ptCompass_'+panel+' [data-stone]:enabled').count(),0);
        assert((await page.locator('#ptStatus_'+panel).textContent()).includes(flower+' rosette'));
      }
      await tab('Guide');
    }
    assert(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
    await page.reload();
    assert.equal(await page.locator('[data-rosette]').count(),0);
    await tab('Postcard Pairs');
    assert(await stone('p',bearing).isDisabled());
    assert.deepEqual(await page.evaluate(key=>JSON.parse(localStorage.getItem(key)).postmark,key),mark);
  }
  await page.evaluate(key=>localStorage.setItem(key,JSON.stringify({postmark:{ver:2,bearing:0}})),key);
  await page.reload();
  await tab('Postcard Pairs');
  assert(await page.locator('#ptBoard_p').isHidden());
  assert.deepEqual(errors,[]);
  await page.close();
}

(async () => {
  const input = process.argv[2];
  if (!input) throw Error('Pass a Field Guide URL or standalone file');
  const url = /^https?:/.test(input) ? input : pathToFileURL(resolve(input)).href;
  const browser = await chromium.launch({executablePath:process.env.CHROME_BIN});
  try {
    for (const touch of [false,true]) await walk(browser,url,touch);
    console.log('PASS Crosswind Rosette: both endings on all eight bearings, three voices and unison, petal counts, panel handoff, restart, reload, muted touch and unknown format.');
  } finally { await browser.close(); }
})().catch(error=>{ console.error(error); process.exitCode=1; });
