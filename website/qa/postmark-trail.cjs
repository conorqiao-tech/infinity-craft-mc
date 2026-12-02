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
      window.tones.push({frequency:this.frequency.value, time:args[0]});
      return start.apply(this,args);
    };
  });
  await page.goto(url);
  const key = url.startsWith('file:') ? 'icfg' : 'infinitycraft.field-guide.v1';
  const tap = locator => touch ? locator.tap() : locator.click();
  const tones = () => page.evaluate(() => window.tones.splice(0));
  const stone = (panel,dir) => page.locator('#ptCompass_'+panel).getByRole('button',{name:'Visit '+names[dir]+' stone',exact:true});
  const tab = name => tap(page.getByRole('tab',{name,exact:true}));
  let standaloneStrip;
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
    const checkNote = async (...frequencies) => {
      const played = await tones();
      const expected = touch ? [] : frequencies.flatMap(f => harmonics.map(h => f*h/(role==='harp'?4:1)));
      const heard = played.map(n=>n.frequency).sort((a,b)=>a-b);
      expected.sort((a,b)=>a-b);
      assert.equal(heard.length,expected.length);
      heard.forEach((value,i)=>assert(Math.abs(value-expected[i])<2));
      if (played.length) assert.equal(new Set(played.map(n=>n.time)).size,1,'Chord tones start together');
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
      await tap(page.locator('#pwStart_p'));
      assert.deepEqual(await tones(),[], 'Picking up the shuttle is silent');
      await tab('Guide');
      const first = flower==='Sun' ? bearing : recall, second = flower==='Sun' ? recall : bearing;
      const printed = bearing===0 ? 1318.51 : 1046.50;
      const knot = printed===1318.51 ? [printed] : [printed,1318.51];
      await tap(stone('g',second));
      assert.deepEqual(await tones(),[], 'Crossing the wrong end cannot spend a stitch');
      for (const [i,dir] of [first,second,choice].entries()) {
        const panel = i===1 ? 'p' : 'g';
        await tab(panel==='p' ? 'Postcard Pairs' : 'Guide');
        await tap(stone(panel,dir));
        await checkNote(...(i===2 ? knot : [dir===bearing ? printed : 1318.51]));
        for (const side of ['p','g']) {
          const woven = page.locator('#ptFig_'+side+' [data-stitches="'+(i+1)+'"]');
          assert.equal(await woven.locator('path').count(),i===2 ? 6 : i+1,'Walked edges plus the three final cross threads');
        }
        if (i===0) {
          await tap(stone(panel,dir));
          assert.deepEqual(await tones(),[], 'Repeating a stitch is silent');
        }
      }
      assert(await page.locator('#pwStart_g').isHidden());
      assert.equal(await page.locator('#ptCompass_g [data-stone]:enabled').count(),0);
      assert.match(await page.locator('#ptStatus_g').innerText(),new RegExp(flower+' weave complete'));
      const stored = () => page.evaluate(k=>JSON.parse(localStorage.getItem(k)).swatch,key);
      if (flower==='Tide' && bearing===1) {
        const old = await stored();
        await page.evaluate(()=>{window.realSet=Storage.prototype.setItem; Storage.prototype.setItem=()=>{throw new Error('full')};});
        await tap(page.locator('#swKeep_g'));
        assert.deepEqual(await stored(),old);
        assert.match(await page.locator('#swStatus_g').innerText(),/Could not save/);
        assert.match(await page.locator('#swFig_g').getAttribute('aria-label'),/Sun swatch.*Notch 1/);
        assert.match(await page.locator('#srFig_g').getAttribute('aria-label'),/Recall, Recall, Sun chord/);
        await page.evaluate(()=>{Storage.prototype.setItem=window.realSet;});
      }
      await tap(page.locator('#swKeep_g'));
      assert.deepEqual(await stored(),{ver:1,flower,mark});
      assert(await page.locator('#swKeep_g').isDisabled());
      assert.equal(await page.locator('#swFig_g [data-cross-threads] path').count(),3);
      await checkNote();
      await tab('Postcard Pairs');
      for (let n=0; n<8; n++) {
        assert.match(await page.locator('#swFig_p').getAttribute('aria-label'),new RegExp('Notch '+n+'\\.'));
        await tap(page.locator('#swPluck_p'));
        await checkNote(...(n===choice ? knot : n===bearing ? [printed] : n===recall ? [1318.51] : []));
        await tap(page.locator('#swTurn_p'));
        await checkNote();
      }
      assert.match(await page.locator('#swFig_g').getAttribute('aria-label'),/Notch 0\./);
      if (bearing < 3) {
        let angle = 0;
        const turnTo = async target => {
          while (angle !== target) {
            await tap(page.locator('#swTurn_p'));
            angle = (angle+1)%8;
          }
        };
        assert(await page.locator('#srClear_p').isDisabled());
        await turnTo((bearing+1)%8);
        await tap(page.locator('#srTap_p'));
        await checkNote();
        assert.match(await page.locator('#srStatus_p').innerText(),/Quiet thread/);
        await turnTo(recall);
        await tap(page.locator('#srTap_p'));
        await checkNote(1318.51);
        await tap(page.locator('#swPluck_p'));
        await checkNote(1318.51);
        await tap(page.locator('#srTap_p'));
        await checkNote(1318.51);
        await turnTo(choice);
        await tap(page.locator('#srTap_p'));
        await checkNote(...knot);
        await turnTo((bearing+1)%8);
        await tab('Guide');
        assert.match(await page.locator('#srFig_g').getAttribute('aria-label'),/Recall, Recall,/);
        for (let beat=0; beat<4; beat++) {
          await tap(page.locator('#srTap_g'));
          await checkNote(...(beat===2 ? knot : [1318.51]));
          assert.match(await page.locator('#srStatus_g').innerText(),new RegExp('Beat '+(1+beat%3)+'/3'));
        }
        if (flower==='Tide' && bearing===1) {
          const before = await page.evaluate(k=>JSON.parse(localStorage.getItem(k)).strip,key);
          await page.evaluate(()=>{window.realSet=Storage.prototype.setItem;Storage.prototype.setItem=()=>{throw new Error('full')};});
          await tap(page.locator('#rsPress_g'));
          assert.deepEqual(await page.evaluate(k=>JSON.parse(localStorage.getItem(k)).strip,key),before);
          assert.match(await page.locator('#rsStatus_g').innerText(),/Could not save/);
          assert.equal(await page.locator('#rsFig_g [data-reader="0"]').count(),1);
          await page.evaluate(()=>{Storage.prototype.setItem=window.realSet;});
        }
        await tap(page.locator('#rsPress_g'));
        await checkNote();
        const strip = await page.evaluate(k=>JSON.parse(localStorage.getItem(k)).strip,key);
        assert.deepEqual(strip,{ver:1,swatch:{ver:1,flower,mark},pins:[recall,recall,choice]});
        standaloneStrip = strip;
        assert.equal(await page.locator('#rsFig_g [data-punch]').count(),4);
        assert(await page.locator('#rsPress_g').isDisabled());
        await tap(page.locator('#srTap_g'));
        await checkNote(1318.51);
        assert(await page.locator('#rsPress_g').isDisabled(),'Replaying the reel cannot print a second strip');
        for (const [control,beat] of [['Back',2],['Back',1],['Next',2],['Next',0]]) {
          const panel = beat===1 ? 'p' : 'g';
          await tab(panel==='g'?'Guide':'Postcard Pairs');
          await tap(page.locator('#rs'+control+'_'+panel));
          await checkNote(...(beat===2 ? knot : [1318.51]));
          for (const side of ['p','g']) assert.equal(await page.locator('#rsFig_'+side+' [data-reader="'+beat+'"]').count(),1);
        }

        if (flower==='Tide') {
          await tap(page.locator('#srClear_g'));
          await checkNote();
          assert(await page.locator('#srClear_g').isDisabled());
        }
        await tab('Postcard Pairs');
        await turnTo(0);
      }

      await tap(page.locator('#swTurn_p'));
      await tab('Guide');
    }
    assert(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
    await page.reload();
    assert.equal(await page.locator('[data-stitches]').count(),0);
    assert.equal(await page.locator('[data-rosette]').count(),0);
    await tab('Postcard Pairs');
    assert(await stone('p',bearing).isDisabled());
    assert(await page.locator('#srClear_p').isDisabled());
    assert.deepEqual(await page.evaluate(key=>JSON.parse(localStorage.getItem(key)).postmark,key),mark);
  }
  await page.evaluate(k=>{
    const data=JSON.parse(localStorage.getItem(k)); delete data.postmark; delete data.skyprint;
    localStorage.setItem(k,JSON.stringify(data));
  },key);
  await page.reload();
  await tab('Postcard Pairs');
  assert(await page.locator('#ptBoard_p').isHidden());
  assert(await page.locator('#swKeep_p').isDisabled());
  await tap(page.locator('#swTurn_p'));
  await tap(page.locator('#swPluck_p'));
  assert.match(await page.locator('#swStatus_p').innerText(),/Tide chord|Quiet thread|Launch|Recall/);
  await page.evaluate(([k,strip])=>localStorage.setItem(k,JSON.stringify({strip,sound:false})),[key,standaloneStrip]);
  await page.reload();
  await tab('Postcard Pairs');
  assert(await page.locator('#swBoard_p').isHidden());
  await tap(page.locator('#rsNext_p'));
  assert.match(await page.locator('#rsStatus_p').innerText(),/Forward · Beat 1/);
  await tap(page.locator('#rsBack_p'));
  assert.match(await page.locator('#rsStatus_p').innerText(),/Backward · Beat 3/);
  assert.deepEqual(await tones(),[]);
  const invalidStrip={...standaloneStrip,pins:[8,8,8]};
  await page.evaluate(([k,strip])=>localStorage.setItem(k,JSON.stringify({strip})),[key,invalidStrip]);
  await page.reload();
  await tab('Guide');
  assert(await page.locator('#rsBoard_g').isHidden());
  assert.deepEqual(await page.evaluate(k=>JSON.parse(localStorage.getItem(k)).strip,key),invalidStrip);
  const future={ver:2,flower:'Unknown',mark:null};
  await page.evaluate(([k,swatch])=>localStorage.setItem(k,JSON.stringify({postmark:{ver:2,bearing:0},swatch})),[key,future]);
  await page.reload();
  await tab('Guide');
  assert(await page.locator('#ptBoard_g').isHidden() && await page.locator('#swBoard_g').isHidden());
  assert.deepEqual(await page.evaluate(k=>JSON.parse(localStorage.getItem(k)).swatch,key),future);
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
    console.log('PASS Reel Strip: one press per take, failed replacement and retry, panel handoff, forward/backward wrap, punched rows and unison, standalone and malformed reload. Swatch Reel: repeating pins, audition, quiet misses, four-step playback and wrap, unison and chord onset, private session reset, both panels, replacement rollback. Rosette Weave and Woven Swatch: eight launch bearings, Sun and Tide, all eight frame plucks, all voices, chord onset and unison, silent threads and muted touch, single press, failed-save retry, panel handoff and standalone reload.');
  } finally { await browser.close(); }
})().catch(error=>{ console.error(error); process.exitCode=1; });
