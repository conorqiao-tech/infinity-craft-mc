// Run with a Field Guide URL or a standalone Claude HTML export.
const assert = require('node:assert/strict');
const {resolve} = require('node:path');
const {pathToFileURL} = require('node:url');
const {chromium} = require('playwright');

async function play(browser, url, touch) {
  const page = await browser.newPage(touch ? {viewport:{width:390,height:844}, hasTouch:true, isMobile:true} : {});
  const errors = [];
  page.on('pageerror', e => errors.push(e.message));
  await page.addInitScript(() => {
    window.notes = [];
    const start = OscillatorNode.prototype.start;
    OscillatorNode.prototype.start = function(...args) {
      window.notes.push({hz:this.frequency.value,time:args[0]});
      return start.apply(this,args);
    };
  });
  await page.goto(url);
  const tap = locator => touch ? locator.tap() : locator.click();
  const id = x => page.locator('#'+x);
  const key = url.startsWith('file:') ? 'icfg' : 'infinitycraft.field-guide.v1';
  const sharedStrip = () => page.evaluate(k=>JSON.parse(localStorage.getItem(k)||'{}').strip,key);
  const tones = () => page.evaluate(()=>window.notes.splice(0));
  assert(await id('scmKept_p').isHidden());
  assert(await id('scmSample_p').isVisible());
  if (touch && await id('sound2').isChecked()) await tap(id('sound2'));
  if (!touch && !await id('sound2').isChecked()) await tap(id('sound2'));
  await tap(id('scmSample_p'));
  await tap(id('scmPick0_p'));
  assert.match(await id('scmStatus_p').innerText(),/Try that column again.*Beat 1\/3/);
  assert.deepEqual(await tones(), []);
  await tap(id('scmPick1_p'));
  const first = await tones();
  assert.equal(first.length,touch ? 0 : 4);
  await tap(page.getByRole('tab',{name:'Guide',exact:true}));
  assert.match(await id('scmStatus_g').innerText(),/Beat 2\/3 · Printed Recall/);
  await tap(id('scmPick0_g'));
  const second = await tones();
  assert.equal(second.length,touch ? 0 : 4);
  if (!touch) assert(first[0].hz>second[0].hz);
  await tap(id('scmPick2_g'));
  const double = await tones();
  assert.deepEqual(double.map(n=>n.hz).sort((a,b)=>a-b),[...first,...second].map(n=>n.hz).sort((a,b)=>a-b));
  if (!touch) assert.equal(new Set(double.map(n=>n.time)).size,1);
  assert.match(await id('scmStatus_g').innerText(),/Countermelody complete · Recall · Launch · Both/);
  assert(await id('scmPick1_g').isDisabled());
  assert.equal(await page.locator('#scmFig_g [data-answer]').count(),3);
  assert.equal(await sharedStrip(),undefined);
  const kept = {ver:1,swatch:{ver:1,flower:'Sun',mark:{ver:1,bearing:0,score:{ver:1,chart:'moon',col:1,role:'harp',note:'moon'}}},pins:[2,2,4]};
  await page.evaluate(([k,strip])=>{
    const data = JSON.parse(localStorage.getItem(k)||'{}');
    localStorage.setItem(k,JSON.stringify({...data,strip}));
  },[key,kept]);
  await page.reload();
  assert(await id('scmPick0_g').isDisabled());
  await tap(id('scmKept_g'));
  await tap(id('scmPick0_g'));
  assert.deepEqual(await tones(),[]);
  await tap(id('scmPick2_g'));
  assert.equal((await tones()).length,touch ? 0 : 4);
  assert.match(await id('scmStatus_g').innerText(),/Beat 2\/3 · Printed Both/);
  await tap(id('scmKept_g'));
  assert.equal(await page.locator('#scmFig_g [data-answer]').count(),0);
  assert.deepEqual(await sharedStrip(),kept);
  assert.deepEqual(errors,[]);
  await page.close();
}

async function offlineShortcut(browser, origin) {
  const context = await browser.newContext();
  try {
    const page = await context.newPage();
    await page.goto(origin);
    await page.waitForFunction(()=>Boolean(navigator.serviceWorker.controller));
    const shortcut = await page.evaluate(async () => {
      const response = await fetch('/manifest.webmanifest');
      const manifest = await response.json();
      return manifest.shortcuts.find(link=>link.name==='Strip Countermelody').url;
    });
    const button = page.getByRole('link',{name:'Play Strip Countermelody'});
    const destination = new URL(await button.getAttribute('href'),origin);
    assert.equal(destination.href,new URL(shortcut,origin).href);
    await context.setOffline(true);
    const offline = await context.newPage();
    const response = await offline.goto(destination.href);
    assert(response.ok() && response.fromServiceWorker());
    await offline.locator('#scmSample_p').click();
    await offline.locator('#scmPick1_p').click();
    assert.match(await offline.locator('#scmStatus_p').innerText(),/Beat 2\/3/);
    console.log('PASS offline: Chrome navigated to the shared homepage and manifest shortcut with networking disabled, received the guide from its service worker and played the sample.');
  } finally { await context.close(); }
}


(async () => {
  const arg = process.argv[2];
  if (!arg) throw Error('Pass a Field Guide URL or standalone file');
  const url = new URL(/^https?:/.test(arg) ? arg : pathToFileURL(resolve(arg)).href);
  url.searchParams.set('play','countermelody');
  url.hash='pairs';
  const browser = await chromium.launch({executablePath:process.env.CHROME_BIN});
  try {
    if (url.protocol !== 'file:') await offlineShortcut(browser,url.origin);
    for (const touch of [false,true]) await play(browser,url.href,touch);
    console.log('PASS Strip Countermelody: fresh sample, silent retry, swapped pitches, simultaneous chord, shared progress, completed notation, unison, restart, kept-strip preservation, reload and muted touch.');
  } finally { await browser.close(); }
})().catch(e=>{console.error(e);process.exitCode=1;});
