// Run with a Field Guide URL or a standalone Claude HTML export.
const assert = require('node:assert/strict');
const {resolve} = require('node:path');
const {pathToFileURL} = require('node:url');
const {chromium, webkit} = require('playwright');

async function play(browser, url, touch, flipOnly) {
  const context = await browser.newContext(touch ? {viewport:{width:390,height:844}, hasTouch:true, isMobile:true} : {});
  try {
  const page = await context.newPage();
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
  if (url.startsWith('file:')) await page.context().route(/^https?:/, route => route.abort());
  await page.goto(url);
  const tap = locator => touch ? locator.tap() : locator.click();
  const id = x => page.locator('#'+x);
  const key = url.startsWith('file:') ? 'icfg' : 'infinitycraft.field-guide.v1';
  const sharedStrip = () => page.evaluate(k=>JSON.parse(localStorage.getItem(k)||'{}').strip,key);
  const tones = () => page.evaluate(()=>window.notes.splice(0));
  const savedFolio = () => page.evaluate(k => JSON.parse(localStorage.getItem(k) || '{}').folio, key);
  const savedFold = () => page.evaluate(k => JSON.parse(localStorage.getItem(k) || '{}').fold, key);
  const frequencies = notes => notes.map(note => note.hz).sort((a,b)=>a-b);
  const cornerNames = ['Northwest','Northeast','Southwest','Southeast'];
  async function playFold(step, corner, expected, panel) {
    await tap(id('foldPlay_'+panel));
    assert.deepEqual(frequencies(await tones()),expected);
    for (const side of ['g','p']) {
      assert.match(await id('foldStatus_'+side).textContent(),new RegExp('Swing '+(step+1)+'/7 · '+cornerNames[corner]));
      const active = id('foldFig_'+side).locator('[data-fold-panel][data-playing="true"]');
      assert.equal(await active.count(),1);
      assert.equal(await active.getAttribute('data-fold-panel'),String(step));
      assert.equal(await active.getAttribute('data-corner'),String(corner));
    }
  }
  async function checkBox(swing, first, last, next, played = -1) {
    const range = 'Loop '+(first+1)+'–'+(last+1)+'.';
    const nextCue = 'Next panel '+(next+1)+'/7 · '+cornerNames[swing[next]]+'.';
    for (const panel of ['g','p']) {
      const fig = id('boxFig_'+panel);
      const status = await id('boxStatus_'+panel).textContent();
      const label = await fig.getAttribute('aria-label');
      assert(status.includes(range) && label.includes(range), 'Range visible and accessible: '+range);
      assert(status.includes(nextCue) && label.includes(nextCue), 'Numbered next corner: '+nextCue);
      const wrapped = played===last && next===first;
      assert.equal(await fig.locator('[data-box-wrap="true"]').count(),wrapped?1:0);
      if (wrapped) {
        const wrapCue = first===last?'This panel repeats.':'Loop wraps to its start.';
        assert(status.includes(wrapCue) && label.includes(wrapCue),'Announced musical wrap: '+wrapCue);
      }
      const teeth = await fig.locator('[data-box-panel]').evaluateAll(groups=>groups.map(g=>({
        index:Number(g.dataset.boxPanel),corner:Number(g.dataset.corner),inLoop:g.dataset.inLoop,
        played:g.dataset.played==='true',next:g.dataset.next==='true'
      })));
      assert.deepEqual(teeth,swing.map((corner,index)=>({
        index,corner,inLoop:String(index>=first && index<=last),played:index===played,next:index===next
      })));
      assert.equal(await id('boxTrimStart_'+panel).isDisabled(), first===last);
      assert.equal(await id('boxTrimEnd_'+panel).isDisabled(), first===last);
    }
  }

  async function crankBox(step, swing, expected, panel) {
    await tap(id('boxCrank_'+panel));
    assert.deepEqual(frequencies(await tones()),expected(swing[step]));
    const cue = 'Played panel '+(step+1)+'/7 · '+cornerNames[swing[step]];
    for (const k of ['g','p']) assert((await id('boxStatus_'+k).textContent()).includes(cue));
  }

  // All indices below address the original seven-panel fold, even after trimming.
  async function checkDuet(swing, first, last, next, played = -1) {
    const reflected = position => first + last - position;
    const name = position => (position+1)+'/7 · '+cornerNames[swing[position]];
    const pair = position => 'lead '+name(position)+' + answer '+name(reflected(position));
    for (const panel of ['g','p']) {
      const fig = id('boxFig_'+panel);
      const status = await id('boxStatus_'+panel).textContent();
      assert.equal(await id('boxDuet_'+panel).getAttribute('aria-pressed'),'true');
      for (const cue of [status, await fig.getAttribute('aria-label')]) {
        assert(cue.includes('Loop '+(first+1)+'–'+(last+1)+'.'));
        assert(cue.includes('Next '+pair(next)), 'Numbered upcoming pair: '+cue);
        if (played>=0) assert(cue.includes('Played '+pair(played)), 'Numbered played pair: '+cue);
        assert.equal(cue.includes('Meet.'),played>=0 && reflected(played)===played);
        assert.equal(cue.includes('Together next.'),reflected(next)===next);
      }
      const positions = await fig.locator('[data-box-panel]').evaluateAll(nodes =>
        nodes.map(n => ['played','answer','next','nextAnswer','meet'].map(key => n.dataset[key]==='true')));
      assert.deepEqual(positions,swing.map((_,i)=>[
        i===played,played>=0 && i===reflected(played),i===next,i===reflected(next),
        i===played && i===reflected(played)
      ]));
    }
  }

  async function crankDuet(swing, expected, first, last, step, panel, relation) {
    const answer = first + last - step;
    // Each reference pulse was measured from this card before either comb was engaged.
    const chord = [...new Set([...expected(swing[step]), ...expected(swing[answer])])].sort((a,b)=>a-b);
    await tap(id('boxCrank_'+panel));
    const heard = await tones();
    assert.deepEqual(frequencies(heard),chord);
    if (!touch) assert.equal(new Set(heard.map(n=>n.time)).size,1,'Both combs sound at one onset');
    await checkDuet(swing,first,last,step===last?first:step+1,step);
    if (!touch) {
      const equalPitches = expected(swing[step]).join(',')===expected(swing[answer]).join(',');
      const acousticRelation = step===answer?'Meet':equalPitches?'Echo':'Harmony';
      if (relation) assert.equal(relation,acousticRelation);
      relation=acousticRelation;
    }
    if (relation) {
      for (const k of ['p','g']) {
        const cue=relation+'.';
        assert((await id('boxStatus_'+k).textContent()).includes(cue),cue);
        assert((await id('boxFig_'+k).getAttribute('aria-label')).includes(cue),cue);
      }
    }
  }

  async function exerciseDuet(swing, expected) {
    // Cutting only the east end breaks the palindrome: panels 1 and 4 now answer in harmony.
    for (let n=0;n<3;n++) await tap(id('boxTrimEnd_p'));
    await crankBox(0,swing,expected,'p');
    const toggle=id('boxDuet_p');
    if (touch) await tap(toggle);
    else await toggle.press('Enter');
    assert.deepEqual(await tones(),[]);
    await checkDuet(swing,0,3,1);
    if (!touch) {
      assert.equal(expected(swing[0]).length,4);
      assert.equal(expected(swing[3]).length,4);
      assert.notDeepEqual(expected(swing[0]),expected(swing[3]));
    }
    // Panels 2/3 share a corner but are distinct positions. Their two combs sound it once.
    assert.equal(swing[1],swing[2]);
    await tap(page.getByRole('tab',{name:'Guide',exact:true}));
    for (const step of [1,2,3,0]) await crankDuet(swing,expected,0,3,step,'g',step===1 || step===2?'Echo':'Harmony');
    await tap(id('boxDuet_g'));
    assert.deepEqual(await tones(),[]);
    await checkBox(swing,0,3,1);
    await crankBox(1,swing,expected,'g');
    await tap(page.getByRole('tab',{name:'Postcard Pairs',exact:true}));
    await tap(toggle);
    await tap(id('boxTrimStart_p'));
    assert.deepEqual(await tones(),[]);
    await checkDuet(swing,1,3,1);
    await crankDuet(swing,expected,1,3,1,'p');
    await crankDuet(swing,expected,1,3,2,'p','Meet'); // Both combs meet on panel 3.
    await tap(id('boxTrimStart_p'));
    await tap(id('boxTrimEnd_p'));
    assert.deepEqual(await tones(),[]);
    await crankDuet(swing,expected,2,2,2,'p','Meet');
    await tap(id('boxReset_p'));
    assert.deepEqual(await tones(),[]);
    await checkDuet(swing,0,6,0);
    await tap(toggle);
    assert.deepEqual(await tones(),[]);
  }

  const dialMotions = ['Meet','Cross','Return'];
  const completedDial = {Meet:[3,3],Cross:[2,1],Return:[0,3]};
  async function checkDial(captures) {
    for (const side of ['p','g']) {
      const windows = id('dialFig_'+side).locator('[data-dial-motion]');
      const states = await windows.evaluateAll(nodes => nodes.map(n =>
        [n.dataset.dialMotion,n.dataset.earned,n.dataset.lead,n.dataset.answer]));
      assert.deepEqual(states,dialMotions.map(motion => {
        const pair = captures[motion];
        return [motion,String(Boolean(pair)),pair && String(pair[0]),pair && String(pair[1])];
      }));
      assert((await id('dialStatus_'+side).textContent()).includes(Object.keys(captures).length+'/3 captured.'));
      const label = await id('dialFig_'+side).getAttribute('aria-label');
      for (const motion of dialMotions) {
        const pair = captures[motion];
        assert(label.includes(motion+': '+(pair ? 'lead '+(pair[0]+1)+'/7' : 'open')));
      }
      assert.equal(await id('dialReplay_'+side).isEnabled(),Object.keys(captures).length===3);
    }
  }

  const phrases = {
    Meet: ['Meet','Cross','Meet','Return','Meet'],
    Cross: ['Cross','Return','Cross','Meet','Cross'],
    Return: ['Return','Meet','Return','Cross','Return']
  };

  async function playFolio(refrain, beat, swing, expected, side) {
    await tap(page.getByRole('tab',{name:side==='p'?'Postcard Pairs':'Guide',exact:true}));
    const parked = await id('rondoStatus_'+side).textContent();
    const motion=phrases[refrain][beat-1];
    const [lead,answer]=completedDial[motion];
    const button=id('folioPlay_'+side);
    if (touch) await tap(button);
    else await button.press('Enter');
    const heard=await tones();
    const chord=[...new Set([...expected(swing[lead]),...expected(swing[answer])])].sort((a,b)=>a-b);
    assert.deepEqual(frequencies(heard),chord,'Printed original chord on beat '+beat);
    if (!touch) assert.equal(new Set(heard.map(n=>n.time)).size,1,'Folio notes sound together');
    const cue='Beat '+beat+'/5 · '+motion+' · lead '+(lead+1)+'/7 · '+cornerNames[swing[lead]]+
      ' + answer '+(answer+1)+'/7 · '+cornerNames[swing[answer]];
    for (const panel of ['p','g']) {
      const fig=id('folioFig_'+panel);
      assert((await id('folioStatus_'+panel).textContent()).includes(cue));
      assert((await fig.getAttribute('aria-label')).includes(cue));
      const marks=await fig.locator('[data-folio-beat]').evaluateAll(nodes=>nodes.map(n=>
        [Number(n.dataset.folioBeat),n.dataset.motion,Number(n.dataset.lead),Number(n.dataset.answer),n.dataset.played==='true']));
      assert.deepEqual(marks,phrases[refrain].map((m,i)=>[i+1,m,...completedDial[m],i+1===beat]));
      assert.equal(await id('rondoStatus_'+panel).textContent(),parked,'Folio playback leaves the conductor parked');
    }
  }

  async function checkProof(earned, canAnswer) {
    for (const panel of ['p','g']) {
      const stamps=id('soundcheckFig_'+panel).locator('[data-soundcheck-stamp]');
      const cells=await stamps.evaluateAll(nodes=>nodes.map(node=>[
        Number(node.dataset.soundcheckStamp),node.dataset.earned,node.dataset.motion || null
      ]));
      assert.deepEqual(cells,[0,1,2].map(i=>[i+1,String(i<earned.length),earned[i] || null]));
      for (const motion of dialMotions)
        assert.equal(await id('soundcheck'+motion+'_'+panel).isEnabled(),canAnswer);
    }
  }

  async function musicInput(prefix, name, side) {
    await tap(page.getByRole('tab',{name:side==='p'?'Postcard Pairs':'Guide',exact:true}));
    const control=id(prefix+name+'_'+side);
    if (touch) await tap(control);
    else await control.press('Enter');
    return tones();
  }

  const repriseInput = (name, side) => musicInput('reprise',name,side);
  const duetInput = (name, side) => musicInput('rd',name,side);
  const inversionInput = (name, side) => musicInput('di',name,side);
  const curtainInput = (name, side) => musicInput('cc',name,side);
  const directions = ['Lower','Same','Higher'];
  let checkedArrangements = false;
  let keptSequence;
  let keptSnapshot;
  const savedPlaybill = () => page.evaluate(k=>JSON.parse(localStorage.getItem(k)||'{}').playbill,key);

  async function checkPlaybillReader(sequence,played) {
    for (const panel of ['g','p']) {
      const board=id('pbBoard_'+panel);
      assert.equal(await board.getAttribute('hidden'),null,'Kept playbill remains available independently');
      const fig=id('pbFig_'+panel);
      const live=id('pbStatus_'+panel);
      assert.equal(await fig.getAttribute('role'),'img');
      assert.equal(await live.getAttribute('role'),'status');
      const cells=await fig.locator('[data-playbill-beat]').evaluateAll(nodes=>nodes.map(n=>[
        Number(n.dataset.playbillBeat),Number(n.dataset.stamp),n.dataset.voice,n.dataset.part,Number(n.dataset.panel),n.dataset.phase]));
      assert.deepEqual(cells,sequence.map((note,i)=>[i+1,note.stamp,note.voice,note.part,note.panel,
        i<played?'played':i===played?'next':'waiting']));
      const status=await live.textContent();
      const label=await fig.getAttribute('aria-label');
      for (const note of sequence) {
        const cue='Stamp '+note.stamp+' · '+note.voice+' '+note.part.toLowerCase()+' · panel '+note.panel;
        assert(label.includes(cue),label);
      }
      if (played===sequence.length) {
        assert.match(status,/playbill complete/i);
      } else {
        const next=sequence[played];
        assert(status.includes('Next: beat '+(played+1)+'/6. Stamp '+next.stamp+' · '+next.voice+' '+
          next.part.toLowerCase()+' · panel '+next.panel),status);
      }
    }
    assert.equal(await id('pbStatus_g').textContent(),await id('pbStatus_p').textContent());
  }

  async function playPrintedNote(sequence,index,side) {
    const notes=await musicInput('pb','Play',side);
    assert.deepEqual(frequencies(notes),sequence[index].pitches,'The playbill sounds only the recorded panel');
    if (!touch) assert.equal(new Set(notes.map(n=>n.time)).size,1,'Printed chord pitches share one onset');
    await checkPlaybillReader(sequence,index+1);
  }

  async function checkSpotlight(sequence,lit,selected = -1) {
    const cues=[sequence[1],sequence[2],sequence[5]];
    for (const side of ['g','p']) {
      const fig=id('spotFig_'+side);
      const live=id('spotStatus_'+side);
      const active=lit>=0 && lit<cues.length;
      const unlocked=lit===cues.length;
      assert.equal((await id('marqueeControls_'+side).getAttribute('hidden'))===null,unlocked);
      for (const action of ['Next','Prev']) assert.equal(await id('marquee'+action+'_'+side).isEnabled(),unlocked);
      assert.equal(await id('spotBoard_'+side).getAttribute('hidden'),null);
      assert.equal(await id('spotStart_'+side).textContent(),lit<0?'Start spotlight':active?'Check cue':'Play again');
      for (const voice of ['Lead','Answer']) assert.equal(await id('spot'+voice+'_'+side).isEnabled(),active);
      assert.equal(await live.getAttribute('role'),'status');
      assert.equal(await fig.getAttribute('role'),'img');
      const lamps=await fig.locator('[data-spotlight-cue]').evaluateAll(nodes=>nodes.map(n=>[
        Number(n.dataset.spotlightCue),Number(n.dataset.stamp),n.dataset.part,n.dataset.phase,
        n.dataset.voice||null,n.hasAttribute('data-panel')?Number(n.dataset.panel):null]));
      assert.deepEqual(lamps,cues.map((note,i)=>[
        i+1,note.stamp,note.part,i<lit?'lit':i===lit?'current':'upcoming',
        i<lit?note.voice:null,i<lit?note.panel:null
      ]),'Only earned lamps reveal which printed panel was played');
      const accessible=await fig.getAttribute('aria-label');
      for (const cue of cues) assert.match(accessible,new RegExp('Stamp '+cue.stamp,'i'));
      if (active) assert.match(await live.textContent(),new RegExp('Stamp '+cues[lit].stamp+'.*'+
        (cues[lit].part==='Call'?'caller':'reply'),'i'));
      const medleyOpen = selected >= 0;
      assert.equal((await id('medleyBoard_'+side).getAttribute('hidden'))===null,medleyOpen);
      if (!medleyOpen) assert.notEqual(await id('encoreBoard_'+side).getAttribute('hidden'),null);
      if (!medleyOpen) {
        assert(await id('medleyPin_'+side).isDisabled());
        assert(await id('medleyPlay_'+side).isDisabled());
      }
      const framed=fig.locator('[data-spotlight-cue][data-marquee="selected"]');
      if (selected<0) {
        assert.equal(await framed.count(),0,'No lamp is framed before a marquee step');
        if (unlocked) assert.match(await live.textContent(),/spotlight complete/i);
      } else {
        assert.equal(await framed.count(),1,'Only the chosen lamp is framed');
        assert.equal(await framed.getAttribute('data-spotlight-cue'),String(selected+1));
        const note=cues[selected];
        const role=note.part==='Call'?'call(?:er)?':'reply';
        assert.match(await live.textContent(),new RegExp('Marquee.*Stamp '+note.stamp+'.*'+note.voice+' '+role+'.*panel '+note.panel,'i'));
        assert.match(accessible,/on the marquee/i);
      }
    }
    assert.equal(await id('spotStatus_g').textContent(),await id('spotStatus_p').textContent());
    assert.equal(await id('spotFig_g').getAttribute('aria-label'),await id('spotFig_p').getAttribute('aria-label'));
  }

  async function checkMedley(slots, playing = -1) {
    for (const side of ['p','g']) {
      assert.equal(await id('medleyBoard_'+side).getAttribute('hidden'),null);
      assert.equal(await id('medleyPin_'+side).isEnabled(),slots.length < 3);
      assert.equal(await id('medleyPlay_'+side).isEnabled(),slots.length === 3);
      const fig = id('medleyFig_'+side);
      assert.equal(await fig.getAttribute('role'),'img');
      assert.equal(await id('medleyStatus_'+side).getAttribute('role'),'status');
      const cells = await fig.locator('[data-medley-slot]').evaluateAll(nodes=>nodes.map(n=>[
        Number(n.dataset.medleySlot),n.dataset.stamp||null,n.dataset.voice||null,n.dataset.part||null,
        n.dataset.panel||null,n.dataset.nowPlaying==='true'
      ]));
      assert.deepEqual(cells,[0,1,2].map(i=>{
        const n=slots[i];
        return [i+1,n?String(n.stamp):null,n?n.voice:null,n?n.part:null,n?String(n.panel):null,i===playing];
      }),'The setlist preserves order and repeat stamps; exactly the last played slot is marked');
      if (playing >= 0) {
        const n=slots[playing];
        assert.match(await id('medleyStatus_'+side).textContent(),
          new RegExp('slot '+(playing+1)+'/3.*stamp '+n.stamp+'.*'+n.voice+' '+(n.part==='Call'?'caller':'reply')+'.*panel '+n.panel,'i'));
      }
    }
    assert.equal(await id('medleyStatus_p').textContent(),await id('medleyStatus_g').textContent());
    assert.equal(await id('medleyFig_p').getAttribute('aria-label'),await id('medleyFig_g').getAttribute('aria-label'));
  }

  async function checkEncore(pins, completed) {
    const order=[3,2,1];
    for (const side of ['g','p']) {
      const figure=id('encoreFig_'+side);
      const status=id('encoreStatus_'+side);
      assert.equal(await figure.getAttribute('role'),'img');
      assert.equal(await status.getAttribute('role'),'status');
      assert(await id('encoreStart_'+side).isEnabled());
      assert.equal(await id('encoreSubmit_'+side).isEnabled(),completed<3);
      const cells=await figure.locator('[data-encore-slot]').evaluateAll(nodes=>nodes.map(n=>[
        Number(n.dataset.encoreSlot),n.dataset.phase,n.dataset.stamp || null
      ]));
      assert.deepEqual(cells,order.map((slot,i)=>[
        slot,i<completed?'earned':i===completed?'current':'waiting',
        i<completed?String(pins[slot-1].stamp):null
      ]));
      assert.match(await status.textContent(),completed===3?/encore complete/i:new RegExp('Find slot '+order[completed],'i'));
    }
    assert.equal(await id('encoreStatus_g').textContent(),await id('encoreStatus_p').textContent());
    assert.equal(await id('encoreFig_g').getAttribute('aria-label'),await id('encoreFig_p').getAttribute('aria-label'));
  }

  let rosetteSequence;
  const savedRosette = () => page.evaluate(k=>JSON.parse(localStorage.getItem(k)||'{}').rosette,key);

  async function checkPetals(sequence, lastPlayed) {
    for (const side of ['g','p']) {
      const fig=id('roseFig_'+side);
      assert.equal(await id('roseBoard_'+side).getAttribute('hidden'),null,'The portable rosette is available');
      assert.equal(await fig.getAttribute('role'),'img');
      assert.equal(await id('roseStatus_'+side).getAttribute('role'),'status');
      const petals=await fig.locator('[data-petal]').evaluateAll(nodes=>nodes.map(n=>[
        Number(n.dataset.petal),Number(n.dataset.slot),Number(n.dataset.stamp),n.dataset.voice,n.dataset.part,
        Number(n.dataset.panel),n.dataset.playing==='true'
      ]));
      assert.deepEqual(petals,sequence.map((note,i)=>[i+1,3-i,note.stamp,note.voice,note.part,note.panel,i===lastPlayed]));
      assert(await fig.getAttribute('aria-label'));
    }
    assert.equal(await id('roseFig_g').getAttribute('aria-label'),await id('roseFig_p').getAttribute('aria-label'));
    assert.equal(await id('roseStatus_g').textContent(),await id('roseStatus_p').textContent());
  }

  async function playPetal(sequence, index, side) {
    const notes=await musicInput('rose','Play',side);
    assert.deepEqual(frequencies(notes),sequence[index].pitches,'The petal sounds its stored chord');
    if (!touch) assert.equal(new Set(notes.map(n=>n.time)).size,1,'The whole chord sounds at one onset');
    assert.match(await id('roseStatus_'+side).textContent(),new RegExp('Played petal '+(index+1)+'/3.*Slot '+(3-index)+'.*Stamp '+sequence[index].stamp,'i'));
    await checkPetals(sequence,index);
  }

  function roundEdge(from, to) {
    return [[1,2],[2,3],[3,1]].find(pair=>pair.includes(from) && pair.includes(to)).join('-');
  }

  async function checkRound(sequence, path, direction) {
    const current=path.at(-1), from=path.at(-2);
    const edges=path.slice(1).map((to,i)=>roundEdge(path[i],to));
    for (const side of ['g','p']) {
      const fig=id('roundFig_'+side), status=id('roundStatus_'+side);
      assert.equal(await fig.getAttribute('role'),'img');
      assert.equal(await status.getAttribute('role'),'status');
      assert.equal(await fig.getAttribute('data-current'),String(current));
      assert.equal(await fig.getAttribute('data-from'),from ? String(from) : '');
      assert.equal(await fig.getAttribute('data-direction'),direction);
      assert.equal(await fig.getAttribute('data-steps'),String(edges.length));
      assert.equal(await fig.getAttribute('data-closed'),String(edges.length===3));
      const petals=await fig.locator('[data-round-petal]').evaluateAll(nodes=>nodes.map(n=>[
        Number(n.dataset.roundPetal), Number(n.dataset.stamp), Number(n.dataset.panel), n.dataset.current==='true'
      ]));
      assert.deepEqual(petals,sequence.map((n,i)=>[i+1,n.stamp,n.panel,i+1===current]),
        'Repeated stamps keep distinct petal positions');
      const arcs=await fig.locator('[data-round-edge]').evaluateAll(nodes=>nodes.map(n=>[
        n.dataset.roundEdge,n.dataset.traced==='true',n.dataset.joined==='true'
      ]).sort((a,b)=>a[0].localeCompare(b[0])));
      assert.deepEqual(arcs,['1-2','2-3','3-1'].map(edge=>[edge,edges.includes(edge),edge===edges.at(-1)]));
      if (from) assert.match(await status.textContent(),new RegExp('Petal '+from+' → '+current,'i'));
      assert.equal(/Round complete/i.test(await status.textContent()),edges.length===3);
    }
    assert.equal(await id('roundStatus_g').textContent(),await id('roundStatus_p').textContent());
    assert.equal(await id('roundFig_g').getAttribute('aria-label'),await id('roundFig_p').getAttribute('aria-label'));
  }

  async function roundStep(sequence, path, direction, side) {
    const from=path.at(-2), to=path.at(-1);
    const heard=await musicInput('round',direction==='clockwise'?'East':'West',side);
    const pitches=[...new Set([...sequence[from-1].pitches,...sequence[to-1].pitches])].sort((a,b)=>a-b);
    assert.deepEqual(frequencies(heard),pitches,'The joined petals sound their original combined pitches once each');
    if (!touch) assert.equal(new Set(heard.map(note=>note.time)).size,1,'Both petals share one onset');
    await checkRound(sequence,path,direction);
  }

  async function exerciseTrio(sequence, labels, path, direction, choices) {
    const act = (name, side) => musicInput('wt', name, side);
    const beats = [];
    async function checkScore(played = 0) {
      for (const side of ['g','p']) {
        const figure = id('wtFig_'+side);
        assert.equal(await figure.getAttribute('role'),'img');
        assert.equal(await figure.getAttribute('data-count'),String(beats.length));
        assert.equal(await figure.getAttribute('data-direction'),direction);
        assert.equal(await figure.getAttribute('data-played'),String(played));
        assert.equal(await figure.getAttribute('data-next'),beats.length===3?String(played%3+1):'');
        assert.equal(await id('wtPlay_'+side).isEnabled(),beats.length===3);
        for (const choice of ['Departure','Arrival','Both']) {
          assert.equal(await id('wt'+choice+'_'+side).isEnabled(),beats.length<3);
        }
        const state = await figure.locator('[data-trio-beat]').evaluateAll(rows => rows.map(row => [
          Number(row.dataset.trioBeat),Number(row.dataset.from),Number(row.dataset.to),
          row.dataset.choice,row.dataset.pitches,row.dataset.phase
        ]));
        assert.deepEqual(state,path.slice(1).map((to,i) => [
          i+1,path[i],to,beats[i]?.choice || '',beats[i]?.label || '',
          played===i+1?'playing':beats[i]?'recorded':i===beats.length?'current':'waiting'
        ]));
        for (const [i,beat] of beats.entries()) {
          const row = figure.locator('[data-trio-beat="'+(i+1)+'"]');
          assert((await row.textContent()).includes(beat.choice));
          assert((await row.textContent()).includes(beat.label),'Pitch names remain visible during muted play');
          const phase = played===i+1?'playing':'recorded';
          assert((await figure.getAttribute('aria-label')).includes(beat.choice+', '+beat.label+', '+phase));
        }
      }
      assert.equal(await id('wtFig_g').getAttribute('aria-label'),await id('wtFig_p').getAttribute('aria-label'));
      assert.equal(await id('wtStatus_g').textContent(),await id('wtStatus_p').textContent());
      assert.equal(await id('wtStatus_p').getAttribute('role'),'status');
    }
    async function checkAnnouncement(action, index, beat) {
      const shared = beat.choice==='Both' && !beat.label.includes(' + ');
      const caption = (touch?'Silent. ':'')+action+' beat '+(index+1)+'/3 · '+beat.choice+' · '+
        (shared?'1 shared pitch: ':'')+beat.label+'.';
      assert((await id('wtStatus_p').textContent()).startsWith(caption),'Expected status: '+caption);
      assert((await id('wtFig_g').getAttribute('aria-label')).includes(caption));
    }
    function checkChord(notes, expected) {
      assert.deepEqual(frequencies(notes),expected,'Playback reproduces the selected original pitches once each');
      if (!touch) assert.equal(new Set(notes.map(n=>n.time)).size,1,'Each chord has one onset');
    }

    const reader = await id('roseStatus_p').textContent();
    assert.deepEqual(await act('Start','g'),[]);
    assert(await id('pcPlay_g').isDisabled());
    const appearance = button => button.evaluate(el=>{
      const style=getComputedStyle(el);
      return [style.backgroundColor,style.borderTopStyle];
    });
    assert.notDeepEqual(await appearance(id('wtPlay_g')),await appearance(id('wtStart_g')),
      'Disabled playback is visibly different from an available action');
    await checkScore();
    for (const [i,choice] of choices.entries()) {
      const source = choice==='Both'?[path[i],path[i+1]]:[choice==='Departure'?path[i]:path[i+1]];
      const pitches = [...new Set(source.flatMap(petal=>sequence[petal-1].pitches))].sort((a,b)=>a-b);
      const names = source.flatMap(petal=>labels[petal-1].split(' + '));
      const label = ['Kite','Half Moon','Ember Peaks'].filter(name=>names.includes(name)).join(' + ');
      checkChord(await act(choice,i===1?'g':'p'),pitches);
      beats.push({choice,pitches,label});
      await checkAnnouncement('Recorded',i,beats[i]);
      await checkScore();
    }
    assert(beats[2].label.split(' + ').some(name => !beats[1].label.split(' + ').includes(name)),
      'The trio must give the Outer partner a distinct pitch, even in muted play');
    for (let tap=0;tap<4;tap++) {
      const i=tap%3;
      assert.equal(await id('pcPlay_g').isEnabled(),tap>=3,'A full trio replay unlocks the canon');
      checkChord(await act('Play',i===1?'p':'g'),beats[i].pitches);
      await checkAnnouncement('Replayed',i,beats[i]);
      await checkScore(i+1);
    }
    const parts=[[0],[1,0],[2,1],[2]];
    for (const pulse of [0,1,2,3,0]) {
      const voices=parts[pulse].map(index=>beats[index]);
      const expected=[...new Set(voices.flatMap(beat=>beat.pitches))].sort((a,b)=>a-b);
      const labels=new Set(voices.flatMap(beat=>beat.label.split(' + ')));
      const label=['Kite','Half Moon','Ember Peaks'].filter(name=>labels.has(name)).join(' + ');
      checkChord(await musicInput('pc','Play',pulse%2?'p':'g'),expected);
      if (pulse === 2) assert(await id('cfEast_g').isDisabled(),'Three canon pulses do not unlock a take');
      for (const side of ['g','p']) {
        const fig=id('pcFig_'+side);
        assert.equal(await fig.getAttribute('data-played'),String(pulse+1));
        assert.equal(await fig.getAttribute('data-next'),String((pulse+1)%4+1));
        const active=fig.locator('[data-phase="playing"]');
        assert.equal(await active.count(),1);
        assert.equal(await active.getAttribute('data-canon-pulse'),String(pulse+1));
        assert.equal(await active.getAttribute('data-lead'),pulse<3?String(pulse+1):'');
        assert.equal(await active.getAttribute('data-echo'),pulse?String(pulse):'');
        assert.equal(await active.getAttribute('data-pitches'),label);
        assert((await fig.textContent()).includes(label),'The active pitches are visible with audio muted');
        const status=await id('pcStatus_'+side).textContent();
        assert(status.startsWith((touch?'Silent. ':'')+'Pulse '+(pulse+1)+'/4 · '));
        assert(status.includes(label));
        assert((await fig.getAttribute('aria-label')).includes(label+', playing'));
      }
      if (pulse===1) {
        checkChord(await act('Play','p'),beats[1].pitches);
        assert.equal(await id('pcFig_p').getAttribute('data-played'),'2','Trio replay does not advance the canon');
      }
    }
    const cutoff = (action, side) => musicInput('cf',action,side);
    assert.deepEqual(await cutoff('East','g'),[], 'Opening a take is silent');
    assert.deepEqual(await cutoff('East','p'),[], 'Counting the current pulse is silent');
    assert.match(await id('cfStatus_p').textContent(),/Cue for pulse 1/);
    const kept = ['Echo','Lead','Echo','Lead'];
    // The first echo and final lead are rests. The overlapping middle pulses each retain beat two.
    const source = [null,beats[1],beats[1],null];
    function checkCut(notes,pulse) {
      if (source[pulse]) checkChord(notes,source[pulse].pitches);
      else assert.deepEqual(notes,[],'An intentional rest produces no oscillator');
    }
    for (const [pulse,voice] of kept.entries()) {
      checkCut(await cutoff(voice,pulse%2?'g':'p'),pulse);
      const label=source[pulse]?.label || 'Rest';
      for (const side of ['g','p']) {
        const fig=id('cfFig_'+side);
        assert.equal(await fig.getAttribute('data-recorded'),String(pulse+1));
        const row=fig.locator('[data-cutoff-pulse="'+(pulse+1)+'"]');
        assert.equal(await row.getAttribute('data-voice'),voice);
        assert.equal(await row.getAttribute('data-pitches'),label);
        assert((await row.textContent()).includes(label));
        assert((await fig.getAttribute('aria-label')).includes('Pulse '+(pulse+1)+', '+voice+', '+label));
        assert((await id('cfStatus_'+side).textContent()).includes('Kept pulse '+(pulse+1)+'/4 · '+voice+' · '+label));
      }
    }
    assert(await id('cfEcho_g').isDisabled());
    assert.match(await id('cfLead_g').textContent(),/fresh take/);
    if (!touch) {
      assert.equal(await page.evaluate(()=>document.activeElement.id),'cfEast_g','Completing with Lead focuses Replay in the same panel');
    }
    assert(await id('flipPlay_p').isDisabled());
    const originalCanon=await id('pcFig_g').getAttribute('data-played');
    let unlocked=false;
    for (const pulse of [0,1,2,3,0]) {
      checkCut(await cutoff('East',pulse%2?'g':'p'),pulse);
      assert.equal(await id('cfFig_g').getAttribute('data-played'),String(pulse+1));
      assert.equal(await id('cfFig_p').locator('[data-phase="playing"]').getAttribute('data-cutoff-pulse'),String(pulse+1));
      unlocked ||= pulse===3;
      assert.equal(await id('flipPlay_p').isEnabled(),unlocked,'Four kept replays unlock the flip');
      assert.match(await id('cfStatus_p').textContent(),/Replayed pulse/);
    }
    const complementary = [beats[0],beats[0],beats[2],beats[2]];
    assert(await id('weaveWest_p').isDisabled());
    let weaveReady=false;
    for (const pulse of [0,1,2,3,0]) {
      const notes=await musicInput('flip','Play',pulse%2?'g':'p');
      checkChord(notes,complementary[pulse].pitches);
      weaveReady ||= pulse===3;
      assert.equal(await id('weaveWest_p').isEnabled(),weaveReady);
      assert.equal(await id('weaveEast_g').isEnabled(),weaveReady);
      if (pulse===3) {
        for (const side of ['g','p']) {
          const fig=id('weaveFig_'+side);
          assert.equal(await fig.locator('[data-next="true"]').getAttribute('data-weave-pulse'),'1');
          assert.equal(await fig.locator('[data-phase="playing"]').count(),0);
          assert((await fig.getAttribute('aria-label')).includes('Next: pulse 1/4'));
          assert.match(await id('flipStatus_'+side).textContent(),/Choose Play west weave or Play east weave/);
        }
      }
      const voice=kept[pulse]==='Lead'?'Echo':'Lead';
      for (const side of ['g','p']) {
        const fig=id('flipFig_'+side);
        const row=fig.locator('[data-phase="playing"]');
        assert.equal(await row.getAttribute('data-flip-pulse'),String(pulse+1));
        assert.equal(await row.getAttribute('data-kept'),kept[pulse]);
        assert.equal(await row.getAttribute('data-flipped'),voice);
        assert.equal(await row.getAttribute('data-pitches'),complementary[pulse].label);
        assert((await fig.getAttribute('aria-label')).includes('flipped '+voice+', '+complementary[pulse].label+', playing'));
        assert((await id('flipStatus_'+side).textContent()).includes('Flipped pulse '+(pulse+1)+'/4 · '+voice+' · '+complementary[pulse].label));
      }
      assert.equal(await id('cfFig_g').getAttribute('data-played'),'1');
    }
    // Two uniform passes cover both sources on all four pulses. Mixed directions must share the cursor.
    assert(await id('shuttlePlay_p').isDisabled());
    const lanes=['West','West','West','West','East','East','East','East','West','East','East','West','East'];
    for (const [step,lane] of lanes.entries()) {
      const pulse=step%4;
      const expectedKept=(pulse%2===0)===(lane==='West');
      const selected=expectedKept?source[pulse]:complementary[pulse];
      const expectedVoice=expectedKept?kept[pulse]:(kept[pulse]==='Lead'?'Echo':'Lead');
      const phrase=expectedKept?'Kept':'Flip';
      const heard=await musicInput('weave',lane,step%2?'p':'g');
      assert.equal(await id('shuttlePlay_g').isEnabled(),step>=3,'Shuttle unlocks only on a full weave lap');
      if (selected) checkChord(heard,selected.pitches);
      else assert.deepEqual(heard,[],'A rest advances the weave without starting an oscillator');
      for (const side of ['p','g']) {
        const fig=id('weaveFig_'+side);
        assert.equal(await fig.getAttribute('data-played'),String(pulse+1));
        assert.equal(await fig.getAttribute('data-lane'),lane);
        const next=fig.locator('[data-next="true"]');
        assert.equal(await next.getAttribute('data-weave-pulse'),String((pulse+1)%4+1));
        assert((await next.textContent()).includes('NEXT'));
        assert((await fig.getAttribute('aria-label')).includes('Next: pulse '+((pulse+1)%4+1)+'/4'));
        const cell=fig.locator('[data-phase="playing"]');
        assert.equal(await cell.count(),1);
        assert.equal(await cell.getAttribute('data-weave-lane'),lane);
        assert.equal(await cell.getAttribute('data-source'),phrase);
        assert.equal(await cell.getAttribute('data-voice'),expectedVoice);
        assert.equal(await cell.getAttribute('data-pitches'),selected?.label||'Rest');
        assert.match(await id('weaveStatus_'+side).textContent(),new RegExp(lane+' · '+phrase+' pulse '+(pulse+1)+'/4'));
      }
      assert.equal(await id('flipFig_g').getAttribute('data-played'),'1');
      assert.equal(await id('cfFig_p').getAttribute('data-played'),'1');
    }
    async function checkReturn(step, savedLanes) {
      const pulse=3-step, lane=savedLanes[pulse];
      const useKept=(pulse%2===0)===(lane==='West');
      const selected=useKept?source[pulse]:complementary[pulse];
      const voice=useKept?kept[pulse]:(kept[pulse]==='Lead'?'Echo':'Lead');
      const heard=await musicInput('shuttle','Play',step%2?'g':'p');
      if (selected) checkChord(heard,selected.pitches);
      else assert.deepEqual(heard,[],'A captured rest consumes its return step silently');
      for (const side of ['p','g']) {
        const fig=id('shuttleFig_'+side);
        assert.equal(await fig.getAttribute('data-played'),String(step+1));
        const stops=await fig.locator('[data-return-step]').evaluateAll(nodes=>nodes.map(n=>[n.dataset.lane,Number(n.dataset.sourcePulse)]));
        assert.deepEqual(stops,[...savedLanes].reverse().map((lane,i)=>[lane,4-i]));
        const cell=fig.locator('[data-phase="playing"]');
        assert.equal(await cell.getAttribute('data-source-pulse'),String(pulse+1));
        assert.equal(await cell.getAttribute('data-voice'),voice);
        assert.equal(await cell.getAttribute('data-pitches'),selected?.label||'Rest');
        assert.equal(await fig.locator('[data-next="true"]').getAttribute('data-return-step'),String((step+1)%4+1));
        assert((await fig.getAttribute('aria-label')).includes('Next: return '+((step+1)%4+1)+'/4'));
        assert((await id('shuttleStatus_'+side).textContent()).includes('Return '+(step+1)+'/4 · '+lane));
      }
    }
    const savedLanes=['West','East','East','West'];
    const sampler=(pick,side)=>musicInput('sampler',pick,side);
    async function checkPool(low, high, last, pick) {
      for (const side of ['g','p']) {
        const fig=id('samplerFig_'+side);
        const meta=await fig.evaluate(n=>[n.dataset.low,n.dataset.high,n.dataset.last,n.dataset.pick]);
        assert.deepEqual(meta,[String(low),String(high),String(last),pick]);
        const cards=await fig.locator('[data-sample-pulse]').evaluateAll(nodes=>nodes.map(n=>[n.dataset.phase,n.dataset.endpoint,n.dataset.last]));
        assert.deepEqual(cards,[1,2,3,4].map(p=>[
          p>=low && p<=high?'available':'sampled',p===low&&p===high?'both':p===low?'first':p===high?'last':'',String(p===last)
        ]));
        assert((await fig.getAttribute('aria-label')).includes('First: pulse '+low+'. Last: pulse '+high));
      }
    }
    assert(await id('samplerFirst_p').isDisabled());
    for (const step of [0,1,2,3]) {
      await checkReturn(step,savedLanes);
      assert.equal(await id('samplerLast_g').isEnabled(),step===3,'All four return taps are required');
    }
    await checkPool(1,4,'','');
    await checkReturn(0,savedLanes);
    let sampleCount=0;
    assert(await id('traceFirst_p').isDisabled());
    for (const [pick,pulse,low,high] of [['Last',4,1,3],['First',1,2,3],['Last',3,2,2],['Last',2,1,4],['First',1,2,4]]) {
      const lane=savedLanes[pulse-1];
      const useKept=(pulse%2===1)===(lane==='West');
      const beat=useKept?source[pulse-1]:complementary[pulse-1];
      const voice=useKept?kept[pulse-1]:(kept[pulse-1]==='Lead'?'Echo':'Lead');
      const heard=await sampler(pick,pulse%2?'g':'p');
      sampleCount++;
      assert.equal(await id('traceLast_g').isEnabled(),sampleCount>=4,'Four actual sampler picks save the ribbon');
      if (beat) checkChord(heard,beat.pitches);
      else assert.deepEqual(heard,[],'A rest consumes the selected original pulse');
      const row=id('samplerFig_p').locator('[data-last="true"]');
      assert.equal(await row.getAttribute('data-sample-pulse'),String(pulse));
      assert.equal(await row.getAttribute('data-lane'),lane);
      assert.equal(await row.getAttribute('data-source'),useKept?'Kept':'Flip');
      assert.equal(await row.getAttribute('data-voice'),voice);
      assert.equal(await row.getAttribute('data-pitches'),beat?.label||'Rest');
      await checkPool(low,high,pulse,pick);
      assert.equal(await id('shuttleFig_g').getAttribute('data-played'),'1','Sampling leaves the return position alone');
    }
    const trace=(end,side)=>musicInput('trace',end,side);
    async function checkTrace(order,played,low,high) {
      const target=order[played%4];
      for (const side of ['g','p']) {
        const fig=id('traceFig_'+side);
        const state=await fig.evaluate(n=>[n.dataset.order,n.dataset.played,n.dataset.low,n.dataset.high,n.dataset.target]);
        assert.deepEqual(state,[order.join(','),String(played),String(low),String(high),String(target)]);
        const next=fig.locator('[data-next="true"]');
        assert.equal(await next.getAttribute('data-source-pulse'),String(target));
        assert((await next.textContent()).includes('NEXT'));
        const accessibility=await fig.getAttribute('aria-label');
        assert(accessibility.includes('Next: step '+(played%4+1)+'/4, source pulse '+target));
        assert(accessibility.includes('First: pulse '+low+'. Last: pulse '+high));
      }
    }
    const savedOrder=[4,1,3,2];
    const rotate=(action,side)=>musicInput('rotation',action,side);
    async function checkDial(start,played) {
      const next=(start-1+played)%4+1, last=played?(next+2)%4+1:'';
      for (const side of ['g','p']) {
        const fig=id('rotationFig_'+side);
        const state=await fig.evaluate(n=>[n.dataset.start,n.dataset.last,n.dataset.next,n.dataset.played,n.dataset.order]);
        assert.deepEqual(state,[String(start),String(last),String(next),String(played),savedOrder.join(',')]);
        for (const [key,slot] of [['start',start],['last',last],['next',next]]) {
          const badge=fig.locator('[data-'+key+'="true"]');
          assert.equal(await badge.count(),slot?1:0);
          if (slot) assert.equal(await badge.getAttribute('data-rotation-slot'),String(slot));
        }
        const label=await fig.getAttribute('aria-label');
        assert(label.includes('Start: slot '+start+'. Next: slot '+next+', source pulse '+savedOrder[next-1]));
        assert(label.includes(last?'Last played: slot '+last+', source pulse '+savedOrder[last-1]:'No pulse played yet'));
      }
    }
    async function rotationNote(start,played) {
      const slot=(start-1+played-1)%4, pulse=savedOrder[slot], lane=savedLanes[pulse-1];
      const useKept=(pulse%2===1)===(lane==='West');
      const beat=useKept?source[pulse-1]:complementary[pulse-1];
      const voice=useKept?kept[pulse-1]:(kept[pulse-1]==='Lead'?'Echo':'Lead');
      const heard=await rotate('Play',slot%2?'g':'p');
      if (beat) checkChord(heard,beat.pitches); else assert.deepEqual(heard,[],'A rotated source rest is silent');
      const row=id('rotationFig_g').locator('[data-last="true"]');
      assert.equal(await row.getAttribute('data-pitches'),beat?.label||'Rest');
      assert.equal(await row.getAttribute('data-lane'),lane);
      assert.equal(await row.getAttribute('data-source'),useKept?'Kept':'Flip');
      assert.equal(await row.getAttribute('data-voice'),voice);
      assert.equal(await row.getAttribute('data-source-pulse'),String(pulse));
      await checkDial(start,played);
    }
    const printControl = id('keepsakePrint_p');
    async function readKeptStitch(pulse, index) {
      const lane = savedLanes[pulse - 1];
      const isKept = (pulse % 2 === 1) === (lane === 'West');
      const beat = isKept ? source[pulse-1] : complementary[pulse-1];
      const heard = await musicInput('keepsake', 'Play', index % 2 ? 'p' : 'g');
      if (beat) checkChord(heard, beat.pitches);
      else assert.deepEqual(heard, [], 'A printed rest advances without playing a note');
      for (const side of ['g','p']) {
        const row = id('keepsakeFig_'+side).locator('[data-phase="last"]');
        assert.equal(await row.getAttribute('data-stitch'), String(index));
        assert.equal(await row.getAttribute('data-pulse'), String(pulse));
        assert((await row.innerText()).includes(beat?.label || 'Rest'));
        assert((await id('keepsakeStatus_'+side).textContent()).includes('Next: stitch '+(index%4+1)));
      }
    }
    assert(await id('rotationPlay_p').isDisabled());
    await checkTrace(savedOrder,0,1,4);
    for (const lastEnd of ['First','Last']) {
      let low=1, high=4;
      for (const [i,pulse] of savedOrder.entries()) {
        const end=low===high?lastEnd:pulse===low?'First':'Last';
        if (low!==high) {
          const before=await id('traceFig_g').getAttribute('aria-label');
          for (const retry of [1,2]) {
            assert.deepEqual(await trace(end==='First'?'Last':'First','g'),[],'Incorrect endpoint is silent');
            await checkTrace(savedOrder,i===0&&lastEnd==='Last'?4:i,low,high);
            assert.equal(await id('traceFig_g').getAttribute('aria-label'),before);
            const cue='Retry '+retry+'. Target: pulse '+pulse+'. First: pulse '+low+'. Last: pulse '+high+'. Choose Trace '+end.toLowerCase()+'.';
            for (const side of ['p','g']) {
              assert.equal(await id('traceStatus_'+side).getAttribute('role'),'status');
              assert.equal(await id('traceStatus_'+side).textContent(),cue);
            }
          }
        }
        const lane=savedLanes[pulse-1];
        const useKept=(pulse%2===1)===(lane==='West');
        const beat=useKept?source[pulse-1]:complementary[pulse-1];
        const voice=useKept?kept[pulse-1]:(kept[pulse-1]==='Lead'?'Echo':'Lead');
        const heard=await trace(end,i%2?'g':'p');
        if (beat) checkChord(heard,beat.pitches);
        else assert.deepEqual(heard,[],'A saved rest scores a successful trace silently');
        assert.doesNotMatch(await id('traceStatus_p').textContent(),/Retry/,'A match clears the retry cue');
        const current=id('traceFig_p').locator('[data-phase="playing"]');
        assert.equal(await current.getAttribute('data-source-pulse'),String(pulse));
        assert.equal(await current.getAttribute('data-lane'),lane);
        assert.equal(await current.getAttribute('data-source'),useKept?'Kept':'Flip');
        assert.equal(await current.getAttribute('data-voice'),voice);
        assert.equal(await current.getAttribute('data-pitches'),beat?.label||'Rest');
        if (end==='First') low++; else high--;
        await checkTrace(savedOrder,i+1,i===3?1:low,i===3?4:high);
        if (lastEnd==='First' && i<3) assert(await id('rotationPlay_p').isDisabled());
        if (lastEnd==='Last') await checkDial(4,1);
        await checkPool(2,4,1,'First');
      }
      if (lastEnd==='First') {
        await checkDial(1,0);
        assert.deepEqual(await rotate('Left','g'),[],'First to fourth is a silent turn');
        await checkDial(4,0);
        await rotationNote(4,1);
        await rotationNote(4,2);
        assert.deepEqual(await rotate('Right','p'),[],'A midphrase turn is silent');
        await checkDial(1,0);
        assert.deepEqual(await rotate('Left','g'),[]);
        for (const played of [1,2,3,4,1]) {
          await rotationNote(4,played);
          if (played === 3) {
            assert.equal(await printControl.count(), 1, 'The earned dial offers a ribbon print control');
            assert(await printControl.isDisabled(), 'A partial rotation cannot print');
          }
        }
        assert(await printControl.isEnabled(), 'An extra stitch preserves the unclaimed print');
        const before = await page.evaluate(k=>JSON.parse(localStorage.getItem(k)).ribbonKeepsake,key);
        await tap(page.getByRole('tab',{name:'Postcard Pairs',exact:true}));
        await page.evaluate(()=>{
          const original = Storage.prototype.setItem;
          Storage.prototype.setItem = function() { Storage.prototype.setItem = original; throw Error('Full storage'); };
        });
        await tap(printControl);
        assert.match(await id('keepsakeStatus_p').innerText(),/Could not save/);
        assert(await printControl.isEnabled());
        assert.deepEqual(await page.evaluate(k=>JSON.parse(localStorage.getItem(k)).ribbonKeepsake,key),before);
        assert.deepEqual(await musicInput('keepsake','Print','p'),[]);
        assert(await printControl.isDisabled(), 'No second copy from this lap');
        assert.equal(await page.evaluate(()=>document.activeElement.id),'keepsakePlay_p');
        assert.deepEqual(await id('keepsakeFig_p').locator('[data-stitch]').evaluateAll(rows=>rows.map(r=>Number(r.dataset.pulse))),[2,4,1,3]);
        for (const [i,pulse] of [2,4,1,3,2].entries()) await readKeptStitch(pulse,i%4+1);
        assert.deepEqual(await musicInput('keepsake','Rewind','g'),[]);
        await readKeptStitch(2,1);
        assert.equal(await id('signalBoard_p').count(), 1, 'A printed ribbon offers Stitch Signals');
        assert(await id('signalNotes_p').isDisabled(), 'Each stitch must be heard before answering');
        assert.equal(await id('hocketBoard_p').count(),1,'A printed ribbon offers Signal Hocket after the signal round');
        assert(await id('hocketBoard_p').isHidden(),'A fresh print must still earn all four flags');
        const handCursor = () => id('keepsakeFig_p').locator('[data-stitch]').evaluateAll(rows => rows.map(r => [r.dataset.pulse, r.dataset.phase]));
        const portableBefore = await handCursor();
        async function signal(action, side) { return musicInput('signal', action, side); }
        for (const [index,pulse] of [2,4,1,3].entries()) {
          const keptLane = (pulse % 2 === 1) === (savedLanes[pulse-1] === 'West');
          const expected = (keptLane ? source : complementary)[pulse-1];
          for (const side of ['g','p']) {
            const heard = await signal('Listen',side);
            if (expected) checkChord(heard,expected.pitches);
            else assert.deepEqual(heard,[], 'The audition of a rest is silent');
            const cue = await id('signalStatus_'+side).textContent();
            assert(cue.includes('Stitch '+(index+1)+'/4') && cue.includes('source '+pulse));
            assert(cue.includes(expected?.label || 'Rest'));
          }
          const wrong = expected ? 'Rest' : 'Notes';
          for (const retry of [1,2]) {
            assert.deepEqual(await signal(wrong,'g'),[]);
            assert((await id('signalStatus_p').textContent()).includes('Retry '+retry+'.'));
            assert.equal(await id('signalFig_p').locator('[data-phase=current]').getAttribute('data-pulse'),String(pulse));
          }
          assert.deepEqual(await signal(expected?'Notes':'Rest','p'),[]);
          assert.equal(await page.evaluate(()=>document.activeElement.id),'signalListen_p');
          for (const side of ['p','g']) {
            assert.equal(await id('signalFig_'+side).locator('[data-phase=matched]').count(),index+1);
            assert(await id('signalRest_'+side).isDisabled());
          }
        }
        assert.match(await id('signalStatus_p').textContent(),/4\/4.*complete/i);
        assert.equal(await id('signalFig_p').locator('[data-phase=current]').count(),0);
        const routeHocket=(choice,side)=>musicInput('hocket',choice,side);
        const printed=[2,4,1,3];
        const originalPitches = printed.map(pulse => {
          const kept = (pulse % 2 === 1) === (savedLanes[pulse-1] === 'West');
          return ((kept ? source : complementary)[pulse-1])?.pitches || [];
        });
        const originalNames = printed.map(pulse => {
          const kept = (pulse % 2 === 1) === (savedLanes[pulse-1] === 'West');
          return (((kept ? source : complementary)[pulse-1])?.label || '').split(' + ').filter(Boolean);
        });
        assert.equal(await id('scodaBoard_p').count(), 1, 'The guide includes Spool Coda');
        assert.equal(await id('unfoldBoard_p').count(), 1, 'The guide includes Coda Unfold');
        assert(await id('unfoldBoard_p').isHidden(), 'Coda Unfold waits for a completed three-fold Spool Coda');
        assert.equal(await id('echoBoard_p').count(), 1, 'The guide includes Unfold Echo');
        assert(await id('echoBoard_p').isHidden(), 'Unfold Echo waits for a completed three-step Coda Unfold');
        assert.equal(await id('cadenceBoard_p').count(), 1, 'The guide includes Echo Cadence');
        for (const panel of ['g','p']) assert(await id('cadenceBoard_'+panel).isHidden(), 'Echo Cadence waits for a three-tap Echo walk');
        assert.equal(await id('refrainBoard_p').count(), 1, 'The guide includes Cadence Refrain');
        for (const panel of ['g','p']) assert(await id('refrainBoard_'+panel).isHidden(), 'Cadence Refrain waits for beat 3 of Echo Cadence');
        assert.equal(await id('pivotBoard_p').count(), 1, 'The guide includes Refrain Pivot');
        for (const panel of ['g','p']) assert(await id('pivotBoard_'+panel).isHidden(), 'Refrain Pivot waits for beat 3 of Cadence Refrain');
        assert.equal(await id('mirrorBoard_p').count(), 1, 'The guide includes Pivot Mirror');
        for (const panel of ['g','p']) assert(await id('mirrorBoard_'+panel).isHidden(), 'Pivot Mirror waits for beat 3 of Refrain Pivot');
        assert.equal(await id('bloomBoard_p').count(), 1, 'The guide includes Mirror Bloom');
        for (const panel of ['g','p']) assert(await id('bloomBoard_'+panel).isHidden(), 'Mirror Bloom waits for beat 3 of Pivot Mirror');
        assert.equal(await id('spiralBoard_p').count(), 1, 'The guide includes Bloom Spiral');
        for (const panel of ['g','p']) assert(await id('spiralBoard_'+panel).isHidden(), 'Bloom Spiral waits for beat 3 of Mirror Bloom');
        assert.equal(await id('crestBoard_p').count(), 1, 'The guide includes Spiral Crest');
        for (const panel of ['g','p']) assert(await id('crestBoard_'+panel).isHidden(), 'Spiral Crest waits for beat 3 of Bloom Spiral');
        assert.equal(await id('tideBoard_p').count(), 1, 'The guide includes Crest Tide');
        for (const panel of ['g','p']) assert(await id('tideBoard_'+panel).isHidden(), 'Crest Tide waits for beat 3 of Spiral Crest');
        assert.equal(await id('spoolBoard_p').count(), 1, 'A printed ribbon offers Hocket Spool');
        assert(await id('spoolBoard_p').isHidden(), 'Wait for the completed fifth beat');
        let previousSpool = null;
        let codaModel = null;
        let unfoldModel = null;
        let echoModel = null;
        let cadenceModel = null;
        let refrainModel = null;
        let pivotModel = null;
        let mirrorModel = null;
        let bloomModel = null;
        let spiralModel = null;
        let crestModel = null;
        let tideModel = null;
        const PITCH = {'Kite':'C6','Half Moon':'E6','Ember Peaks':'G6'};
        const pickLabel = (model, i) => model.names[i].map(name => PITCH[name]).join('/') || 'Rest';
        const sortChords = text => text.replace(/(Pick \d+ |\d+:)([^\s,.]+)/g, (m,a,b) => a+b.split('/').sort().join('/'));
        const sameTones = (a, b) => a.length > 0 && a.length === b.length && a.every(x => b.includes(x));
        let heardUnison = false;
        let heardUnfoldUnison = false;
        let testedUnfoldRestCenter = false;
        let checkedUnfoldGuest = false;
        let heardEchoUnison = false;
        let testedEchoRestCenter = false;
        let checkedEchoGuest = false;
        let heardCadenceUnison = false;
        let testedCadenceRestCenter = false;
        let checkedCadenceGuest = false;
        let checkedCadenceSoloNonLeak = false;
        let checkedCadenceAccentOverride = false;
        let checkedCadenceAccentCenter = false;
        let checkedCadenceRestPairAccent = false;
        let heardCadenceAccentUnison = false;
        const cadenceWalks = [];
        let heardRefrainUnison = false;
        let testedRefrainRestCenter = false;
        let checkedRefrainGuest = false;
        let checkedRefrainHushDrop = false;
        let checkedRefrainHushCenter = false;
        let checkedRefrainHushNonMutate = false;
        let checkedRefrainFocusPreserve = false;
        let checkedRefrainMidPassNonLeak = false;
        let checkedRefrainRepeatedMixedModes = false;
        const refrainPasses = [];
        let heardPivotUnison = false;
        let testedPivotRestCenter = false;
        let testedPivotRestPartner = false;
        let checkedPivotGuest = false;
        let checkedPivotPartnerIsolation = false;
        let checkedPivotAudiblePartnerIsolation = false;
        let checkedPivotCenter = false;
        let checkedPivotNonMutate = false;
        let checkedPivotFocusPreserve = false;
        let checkedPivotMidPassNonLeak = false;
        let checkedPivotRepeatedMixedModes = false;
        const pivotPasses = [];
        let heardMirrorUnison = false;
        let testedMirrorRestCenter = false;
        let checkedMirrorGuest = false;
        let checkedMirrorCenter = false;
        let checkedMirrorPartnerToLead = false;
        let checkedMirrorLeadToPartner = false;
        let checkedMirrorLeadNonMutate = false;
        let checkedMirrorBothSymmetric = false;
        let checkedMirrorNonMutate = false;
        let checkedMirrorFocusPreserve = false;
        let checkedMirrorMidPassNonLeak = false;
        let checkedMirrorUpcomingPartner = false;
        const mirrorPasses = [];
        let heardBloomUnison = false;
        let testedBloomRestCenter = false;
        let checkedBloomGuest = false;
        let checkedBloomCenter = false;
        let checkedBloomPartnerToLead = false;
        let checkedBloomLeadToBoth = false;
        let checkedBloomBothToPartner = false;
        let checkedBloomNonMutate = false;
        let checkedBloomLeadNonMutate = false;
        let checkedBloomBothNonMutate = false;
        let checkedBloomFocusPreserve = false;
        let checkedBloomMidPassNonLeak = false;
        let checkedBloomUpcomingPartner = false;
        let checkedBloomVoiceReversal = false;
        let checkedBloomHocketBoundary = false;
        const bloomPasses = [];
        let checkedSpiralGuest = false;
        let checkedSpiralCenter = false;
        let checkedSpiralLeadToPartner = false;
        let checkedSpiralPartnerToBoth = false;
        let checkedSpiralBothToLead = false;
        let checkedSpiralLeadNonMutate = false;
        let checkedSpiralPartnerNonMutate = false;
        let checkedSpiralBothNonMutate = false;
        let checkedSpiralFocusPreserve = false;
        let checkedSpiralMidPassNonLeak = false;
        let checkedSpiralUpcomingPartner = false;
        let checkedSpiralRotation = false;
        let checkedSpiralHocketBoundary = false;
        let heardSpiralUnison = false;
        let testedSpiralRestCenter = false;
        const spiralPasses = [];
        let checkedCrestGuest = false;
        let checkedCrestCenter = false;
        let checkedCrestLeadToBoth = false;
        let checkedCrestPartnerToBoth = false;
        let checkedCrestBothToLead = false;
        let checkedCrestNonMutate = false;
        let checkedCrestUpcomingPartner = false;
        let checkedCrestRotation = false;
        let checkedCrestHocketBoundary = false;
        let heardCrestUnison = false;
        let testedCrestRestCenter = false;
        const crestPasses = [];
        let checkedTideGuest = false;
        let checkedTideCenter = false;
        let checkedTideLeadToBoth = false;
        let checkedTidePartnerToBoth = false;
        let checkedTideBothToPartner = false;
        let checkedTideLeadNonMutate = false;
        let checkedTidePartnerNonMutate = false;
        let checkedTideBothNonMutate = false;
        let checkedTideFocusPreserve = false;
        let checkedTideMidPassNonLeak = false;
        let checkedTideUpcomingPartner = false;
        let checkedTideSwap = false;
        let checkedTideHocketBoundary = false;
        let heardTideUnison = false;
        let testedTideRestCenter = false;
        let checkedTideButtonFocus = false;
        let checkedTideSpoolRefill = false;
        let checkedTideReplacementVoices = false;
        const tidePasses = [];
        function expectedCard(model, fold) {
          const lead = model.order[fold], partner = model.order[4-fold], center = lead === partner;
          const status = fold === model.next ? 'active' : model.history[fold] ? 'done' : 'upcoming';
          const entry = status === 'done' ? model.history[fold] : null;
          const one = 'Pick '+(lead+1)+' '+pickLabel(model,lead), two = one+' and Pick '+(partner+1)+' '+pickLabel(model,partner);
          const mode = center ? 'Final, '+one : !entry ? 'Lead or both, '+two : !entry.both ? 'Lead only, '+one :
            (entry.unison ? 'Unison, ' : 'Both, ')+two;
          const rest = i => !model.names[i].length;
          return {
            status, bridge: !!entry?.both,
            title: ['1. OUTER','2. INNER','3. CENTER'][fold],
            icon: {done:'✓', active:'▶', upcoming:''}[status],
            border: {done:'solid 1px', active:'double 4px', upcoming:'dotted 1px'}[status],
            summary: ['Outer pair','Inner pair','Center'][fold]+' '+(entry ? 'played' : status)+': '+mode+'.',
            badge: center ? 'FINAL 1×' : !entry ? (status === 'active' ? 'NEXT' : 'READY') :
              !entry.both ? 'LEAD 1×' : entry.unison ? 'UNISON 1×' : 'BOTH 2×',
            shapes: center ? [rest(lead) ? '◇' : '▶●◀'] : [rest(lead) ? '◇' : '●', rest(partner) ? '◇' : entry?.both ? '●' : '○'],
            labels: (center ? [lead] : [lead, partner]).map(i => sortChords((i+1)+':'+pickLabel(model,i)))
          };
        }
        async function checkCoda(model) {
          for (const panel of ['g','p']) {
            const cards = id('scodaFig_'+panel).locator('.scoda-card');
            assert.equal(await cards.count(), 3, 'Spool Coda shows three cards');
            for (let fold = 0; fold < 3; fold++) {
              const want = expectedCard(model, fold);
              const seen = await cards.nth(fold).evaluate(el => {
                const icon = el.querySelector('.scoda-title .scoda-icon'), style = getComputedStyle(el);
                const marks = [...el.querySelectorAll('.scoda-node i')];
                return {
                  title: el.querySelector('.scoda-title').textContent.slice(icon.textContent.length),
                  icon: icon.textContent, iconHidden: icon.getAttribute('aria-hidden'),
                  state: el.dataset.state, current: el.getAttribute('aria-current'), tabindex: el.getAttribute('tabindex'),
                  role: el.getAttribute('role'), label: el.getAttribute('aria-label'),
                  shapes: marks.map(i => i.textContent), marksHidden: marks.every(i => i.getAttribute('aria-hidden') === 'true'),
                  roles: [...el.querySelectorAll('.scoda-node')].map(n => n.dataset.role),
                  labels: [...el.querySelectorAll('.scoda-node b')].map(b => b.textContent),
                  bridges: [...el.querySelectorAll('.scoda-bridge')].map(b => b.textContent+'|'+b.getAttribute('aria-hidden')),
                  badge: el.querySelector('.scoda-badge').textContent,
                  border: style.borderTopStyle+' '+style.borderTopWidth,
                  columns: getComputedStyle(el.parentElement).gridTemplateColumns.trim().split(/\s+/).length,
                  row: el.parentElement.children[0].getBoundingClientRect().top === el.getBoundingClientRect().top
                };
              });
              const where = panel+' card '+(fold+1);
              assert.equal(seen.title, want.title, where);
              assert.equal(seen.icon, want.icon, where+' header icon');
              assert.equal(seen.iconHidden, 'true');
              assert.equal(seen.state, want.status, where+' state');
              assert.equal(seen.current, want.status === 'active' ? 'step' : null, where+' aria-current');
              assert.equal(seen.tabindex, '0');
              assert.equal(seen.role, 'button');
              assert.equal(seen.border, want.border, where+' border');
              assert.equal(seen.columns, 3, 'Cards sit in three columns');
              assert(seen.row, 'The three cards sit side by side');
              assert.deepEqual(seen.shapes, want.shapes, where+' node shapes '+JSON.stringify([seen.shapes, want.shapes]));
              assert(seen.marksHidden, 'Node shapes are decorative');
              assert.deepEqual(seen.roles, fold === 2 ? ['center'] : ['lead','partner'], 'Lead sits left of partner');
              assert.deepEqual(seen.labels.map(sortChords), want.labels, where+' pick:pitch '+JSON.stringify([seen.labels, want.labels]));
              assert.deepEqual(seen.bridges, want.bridge ? ['═══|true'] : [], where+' bridge');
              assert.equal(seen.badge, want.badge, where+' badge');
              assert.equal(sortChords(seen.label), sortChords(want.title+'. '+want.summary), where+' accessible label');
            }
          }
        }
        async function readCard(model, side, fold, keyName) {
          const card = id('scodaFig_'+side).locator('.scoda-card').nth(fold);
          if (touch) await tap(card);
          else await card.press(keyName);
          assert.deepEqual(await tones(), [], 'Reading a card plays nothing');
          const want = sortChords(expectedCard(model, fold).summary);
          for (const panel of ['g','p']) {
            assert.equal(sortChords(await id('scodaStatus_'+panel).textContent()), want);
            assert.equal(await id('scodaFig_'+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-fold'),
              String(model.next), 'Reading a card does not advance the coda');
          }
          if (!touch) {
            const ring = await card.evaluate(el => [document.activeElement === el, getComputedStyle(el).outlineStyle, getComputedStyle(el).outlineWidth]);
            assert.deepEqual(ring, [true, 'solid', '3px'], 'A focused card shows a high-contrast ring');
          }
        }
        function expectedUnfoldCard(model, step) {
          const fold = 2 - step;
          const lead = model.order[fold], partner = model.order[4 - fold], center = lead === partner;
          const status = step === model.step ? 'active' : model.history[step] ? 'done' : 'upcoming';
          const entry = status === 'done' ? model.history[step] : null;
          const one = 'Pick '+(lead+1)+' '+pickLabel(model,lead), two = one+' and Pick '+(partner+1)+' '+pickLabel(model,partner);
          const savedBoth = center ? false : model.modes[fold];
          const mode = center ? 'Single, '+one : !entry ? 'Kept '+(savedBoth ? 'both' : 'lead')+' or flipped, '+two :
            (entry.flipped ? 'Flipped, ' : 'Kept, ') + (!entry.both ? 'Lead only, '+one : (entry.unison ? 'Unison, ' : 'Both, ')+two);
          const rest = i => !model.names[i].length;
          return {
            status, bridge: !!entry?.both,
            title: ['1. CENTER','2. INNER','3. OUTER'][step],
            icon: {done:'✓', active:'▶', upcoming:''}[status],
            border: {done:'solid 1px', active:'double 4px', upcoming:'dotted 1px'}[status],
            summary: ['Center','Inner pair','Outer pair'][step]+' '+(entry ? 'played' : status)+': '+mode+'.',
            badge: center ? 'CENTER 1×' : !entry ? (status === 'active' ? 'NEXT' : 'READY') :
              !entry.both ? 'LEAD 1×' : entry.unison ? 'UNISON 1×' : 'BOTH 2×',
            shapes: center ? [rest(lead) ? '◇' : '▶●◀'] : [rest(lead) ? '◇' : '●', rest(partner) ? '◇' : entry?.both ? '●' : '○'],
            labels: (center ? [lead] : [lead, partner]).map(i => sortChords((i+1)+':'+pickLabel(model,i)))
          };
        }
        async function checkUnfold(model) {
          for (const panel of ['g','p']) {
            assert.equal(await id('unfoldBoard_'+panel).getAttribute('hidden'), null, 'Coda Unfold is unlocked on panel '+panel);
            const cards = id('unfoldFig_'+panel).locator('.scoda-card');
            assert.equal(await cards.count(), 3, 'Coda Unfold shows three cards');
            for (let step = 0; step < 3; step++) {
              const want = expectedUnfoldCard(model, step);
              const seen = await cards.nth(step).evaluate(el => {
                const icon = el.querySelector('.scoda-title .scoda-icon'), style = getComputedStyle(el);
                const marks = [...el.querySelectorAll('.scoda-node i')];
                return {
                  title: el.querySelector('.scoda-title').textContent.slice(icon.textContent.length),
                  icon: icon.textContent, iconHidden: icon.getAttribute('aria-hidden'),
                  state: el.dataset.state, current: el.getAttribute('aria-current'), tabindex: el.getAttribute('tabindex'),
                  role: el.getAttribute('role'), label: el.getAttribute('aria-label'),
                  shapes: marks.map(i => i.textContent), marksHidden: marks.every(i => i.getAttribute('aria-hidden') === 'true'),
                  roles: [...el.querySelectorAll('.scoda-node')].map(n => n.dataset.role),
                  labels: [...el.querySelectorAll('.scoda-node b')].map(b => b.textContent),
                  bridges: [...el.querySelectorAll('.scoda-bridge')].map(b => b.textContent+'|'+b.getAttribute('aria-hidden')),
                  badge: el.querySelector('.scoda-badge').textContent,
                  border: style.borderTopStyle+' '+style.borderTopWidth,
                  columns: getComputedStyle(el.parentElement).gridTemplateColumns.trim().split(/\s+/).length,
                  row: el.parentElement.children[0].getBoundingClientRect().top === el.getBoundingClientRect().top
                };
              });
              const where = panel+' unfold card '+(step+1);
              assert.equal(seen.title, want.title, where);
              assert.equal(seen.icon, want.icon, where+' header icon');
              assert.equal(seen.iconHidden, 'true');
              assert.equal(seen.state, want.status, where+' state');
              assert.equal(seen.current, want.status === 'active' ? 'step' : null, where+' aria-current');
              assert.equal(seen.tabindex, '0');
              assert.equal(seen.role, 'button');
              assert.equal(seen.border, want.border, where+' border');
              assert.equal(seen.columns, 3, 'Unfold cards sit in three columns');
              assert(seen.row, 'The three unfold cards sit side by side');
              assert.deepEqual(seen.shapes, want.shapes, where+' node shapes '+JSON.stringify([seen.shapes, want.shapes]));
              assert(seen.marksHidden, 'Node shapes are decorative');
              assert.deepEqual(seen.roles, step === 0 ? ['center'] : ['lead','partner'], 'Lead sits left of partner');
              assert.deepEqual(seen.labels.map(sortChords), want.labels, where+' pick:pitch '+JSON.stringify([seen.labels, want.labels]));
              assert.deepEqual(seen.bridges, want.bridge ? ['═══|true'] : [], where+' bridge');
              assert.equal(seen.badge, want.badge, where+' badge');
              assert.equal(sortChords(seen.label), sortChords(want.title+'. '+want.summary), where+' accessible label');
            }
          }
        }
        async function readUnfoldCard(model, side, step, keyName) {
          const card = id('unfoldFig_'+side).locator('.scoda-card').nth(step);
          if (touch) await tap(card);
          else await card.press(keyName);
          assert.deepEqual(await tones(), [], 'Reading an unfold card plays nothing');
          const want = sortChords(expectedUnfoldCard(model, step).summary);
          for (const panel of ['g','p']) {
            assert.equal(await id('unfoldStatus_'+panel).getAttribute('role'), 'status', 'unfoldStatus_'+panel+' has role=status');
            assert.equal(await id('unfoldStatus_'+panel).getAttribute('aria-atomic'), 'true', 'unfoldStatus_'+panel+' has aria-atomic=true');
            assert.equal(sortChords(await id('unfoldStatus_'+panel).textContent()), want);
            assert.equal(await id('unfoldFig_'+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-step'),
              String(model.step), 'Reading an unfold card does not advance the step');
          }
          if (!touch) {
            const ring = await card.evaluate(el => [document.activeElement === el, getComputedStyle(el).outlineStyle, getComputedStyle(el).outlineWidth]);
            assert.deepEqual(ring, [true, 'solid', '3px'], 'A focused unfold card shows a high-contrast ring');
          }
        }
        async function stepUnfold(model, flipped, side) {
          const step = model.step;
          const fold = 2 - step;
          const lead = model.order[fold], partner = model.order[4 - fold];
          const center = lead === partner;
          const savedBoth = center ? false : model.modes[fold];
          const both = center ? false : (flipped ? !savedBoth : savedBoth);
          const expected = [...new Set([...model.recorded[lead], ...(both ? model.recorded[partner] : [])])].sort((a,b)=>a-b);
          const result = await musicInput('unfold', flipped ? 'Flip' : 'Kept', side);
          if (expected.length) checkChord(result, expected);
          else assert.deepEqual(result, [], 'An unfold rest stays silent');
          const unison = both && sameTones(model.names[lead], model.names[partner]);
          heardUnfoldUnison ||= unison;
          if (step === 0 && model.history[0]) model.history = [null, null, null];
          model.history[step] = {both, flipped: !center && flipped, unison};
          model.step = (step + 1) % 3;
          const played = expectedUnfoldCard({...model, step: -1}, step).summary;
          for (const panel of ['g','p']) {
            const cue = await id('unfoldStatus_'+panel).textContent();
            assert(sortChords(cue).endsWith(sortChords(played)), cue+' / '+played);
          }
          await checkUnfold(model);
          await readUnfoldCard(model, side, (step + 2) % 3, step % 2 ? 'Space' : 'Enter');
          return result;
        }
        function expectedEchoCard(model, step) {
          const fold = 2 - step;
          const lead = model.order[fold], partner = model.order[4 - fold], center = lead === partner;
          const status = step === model.cursor ? 'active' : model.history[step] ? 'done' : 'upcoming';
          const entry = status === 'done' ? model.history[step] : null;
          const one = 'Pick '+(lead+1)+' '+pickLabel(model,lead), two = one+' and Pick '+(partner+1)+' '+pickLabel(model,partner);
          const recordedBoth = center ? false : model.modes[step - 1];
          const recordedUnison = recordedBoth && sameTones(model.names[lead], model.names[partner]);
          const modeWord = !recordedBoth ? 'Lead only' : recordedUnison ? 'Unison' : 'Both';
          const mode = center ? (entry ? entry.dir + ', Single, ' + one : 'Single, ' + one)
            : !entry ? modeWord + ', forward or backward, ' + two
            : entry.dir + ', ' + (!entry.both ? 'Lead only, ' + one : (entry.unison ? 'Unison, ' : 'Both, ') + two);
          const rest = i => !model.names[i].length;
          return {
            status, bridge: recordedBoth,
            title: ['1. CENTER','2. INNER','3. OUTER'][step],
            icon: {done:'✓', active:'▶', upcoming:''}[status],
            border: {done:'solid 1px', active:'double 4px', upcoming:'dotted 1px'}[status],
            summary: ['Center','Inner pair','Outer pair'][step]+' '+(entry ? 'played' : status)+': '+mode+'.',
            badge: center ? 'CENTER 1×' : !recordedBoth ? 'LEAD 1×' : recordedUnison ? 'UNISON 1×' : 'BOTH 2×',
            shapes: center ? [rest(lead) ? '◇' : '▶●◀'] : [rest(lead) ? '◇' : '●', rest(partner) ? '◇' : recordedBoth ? '●' : '○'],
            labels: (center ? [lead] : [lead, partner]).map(i => sortChords((i+1)+':'+pickLabel(model,i)))
          };
        }
        async function checkEcho(model) {
          for (const panel of ['g','p']) {
            assert.equal(await id('echoBoard_'+panel).getAttribute('hidden'), null, 'Unfold Echo is unlocked on panel '+panel);
            const cards = id('echoFig_'+panel).locator('.scoda-card');
            assert.equal(await cards.count(), 3, 'Unfold Echo shows three cards');
            for (let step = 0; step < 3; step++) {
              const want = expectedEchoCard(model, step);
              const seen = await cards.nth(step).evaluate(el => {
                const icon = el.querySelector('.scoda-title .scoda-icon'), style = getComputedStyle(el);
                const marks = [...el.querySelectorAll('.scoda-node i')];
                return {
                  title: el.querySelector('.scoda-title').textContent.slice(icon.textContent.length),
                  icon: icon.textContent, iconHidden: icon.getAttribute('aria-hidden'),
                  state: el.dataset.state, current: el.getAttribute('aria-current'), tabindex: el.getAttribute('tabindex'),
                  role: el.getAttribute('role'), label: el.getAttribute('aria-label'),
                  shapes: marks.map(i => i.textContent), marksHidden: marks.every(i => i.getAttribute('aria-hidden') === 'true'),
                  roles: [...el.querySelectorAll('.scoda-node')].map(n => n.dataset.role),
                  labels: [...el.querySelectorAll('.scoda-node b')].map(b => b.textContent),
                  bridges: [...el.querySelectorAll('.scoda-bridge')].map(b => b.textContent+'|'+b.getAttribute('aria-hidden')),
                  badge: el.querySelector('.scoda-badge').textContent,
                  border: style.borderTopStyle+' '+style.borderTopWidth,
                  columns: getComputedStyle(el.parentElement).gridTemplateColumns.trim().split(/\s+/).length,
                  row: el.parentElement.children[0].getBoundingClientRect().top === el.getBoundingClientRect().top
                };
              });
              const where = panel+' echo card '+(step+1);
              assert.equal(seen.title, want.title, where);
              assert.equal(seen.icon, want.icon, where+' header icon');
              assert.equal(seen.iconHidden, 'true');
              assert.equal(seen.state, want.status, where+' state');
              assert.equal(seen.current, want.status === 'active' ? 'step' : null, where+' aria-current');
              assert.equal(seen.tabindex, '0');
              assert.equal(seen.role, 'button');
              assert.equal(seen.border, want.border, where+' border');
              assert.equal(seen.columns, 3, 'Echo cards sit in three columns');
              assert(seen.row, 'The three echo cards sit side by side');
              assert.deepEqual(seen.shapes, want.shapes, where+' node shapes '+JSON.stringify([seen.shapes, want.shapes]));
              assert(seen.marksHidden, 'Node shapes are decorative');
              assert.deepEqual(seen.roles, step === 0 ? ['center'] : ['lead','partner'], 'Lead sits left of partner');
              assert.deepEqual(seen.labels.map(sortChords), want.labels, where+' pick:pitch '+JSON.stringify([seen.labels, want.labels]));
              assert.deepEqual(seen.bridges, want.bridge ? ['═══|true'] : [], where+' bridge');
              assert.equal(seen.badge, want.badge, where+' badge');
              assert.equal(sortChords(seen.label), sortChords(want.title+'. '+want.summary), where+' accessible label');
            }
          }
        }
        async function readEchoCard(model, side, step, keyName) {
          const card = id('echoFig_'+side).locator('.scoda-card').nth(step);
          if (touch) await tap(card);
          else await card.press(keyName);
          assert.deepEqual(await tones(), [], 'Reading an echo card plays nothing');
          const want = sortChords(expectedEchoCard(model, step).summary);
          for (const panel of ['g','p']) {
            assert.equal(await id('echoStatus_'+panel).getAttribute('role'), 'status', 'echoStatus_'+panel+' has role=status');
            assert.equal(await id('echoStatus_'+panel).getAttribute('aria-atomic'), 'true', 'echoStatus_'+panel+' has aria-atomic=true');
            assert.equal(sortChords(await id('echoStatus_'+panel).textContent()), want);
            assert.equal(await id('echoFig_'+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-step'),
              String(model.cursor), 'Reading an echo card does not advance the cursor');
          }
          if (!touch) {
            const ring = await card.evaluate(el => {
              const s = getComputedStyle(el);
              return [document.activeElement === el, s.outlineStyle, s.outlineWidth, s.outlineColor];
            });
            assert.deepEqual(ring, [true, 'solid', '3px', 'rgb(255, 255, 255)'], 'A focused echo card shows a high-contrast white ring');
          }
        }
        function expectedCadenceCard(model, beat) {
          const step = model.steps[beat], fold = 2 - step;
          const lead = model.order[fold], partner = model.order[4 - fold], center = lead === partner;
          const status = beat === model.index ? 'active' : model.history[beat] ? 'done' : 'upcoming';
          const entry = status === 'done' ? model.history[beat] : null;
          const one = 'Pick '+(lead+1)+' '+pickLabel(model,lead), two = one+' and Pick '+(partner+1)+' '+pickLabel(model,partner);
          const recordedBoth = center ? false : model.modes[step - 1];
          // Unplayed cards show the recorded participation; played cards show what actually sounded (Kept or Accent).
          const shownBoth = center ? false : entry ? entry.both : recordedBoth;
          const shownUnison = shownBoth && sameTones(model.names[lead], model.names[partner]);
          const word = !shownBoth ? 'Lead only' : shownUnison ? 'Unison' : 'Both';
          const head = 'Beat '+(beat+1)+' '+(entry ? 'played' : status)+': '+['Center','Inner pair','Outer pair'][step]+', ';
          const summary = center ? head+(entry ? entry.action+', ' : '')+'Single, '+one+'.'
            : !entry ? head+word+', kept or accent, '+two+'.'
            : head+entry.action+', '+(shownBoth ? word+', '+two : 'Lead only, '+one)+'.';
          const rest = i => !model.names[i].length;
          return {
            status, center, bridge: shownBoth,
            title: (beat+1)+'. '+['CENTER','INNER','OUTER'][step],
            icon: {done:'✓', active:'▶', upcoming:''}[status],
            border: {done:'solid 1px', active:'double 4px', upcoming:'dotted 1px'}[status],
            summary,
            badge: center ? 'CENTER 1×' : !shownBoth ? 'LEAD 1×' : shownUnison ? 'UNISON 1×' : 'BOTH 2×',
            shapes: center ? [rest(lead) ? '◇' : '▶●◀'] : [rest(lead) ? '◇' : '●', rest(partner) ? '◇' : shownBoth ? '●' : '○'],
            labels: (center ? [lead] : [lead, partner]).map(i => sortChords((i+1)+':'+pickLabel(model,i)))
          };
        }
        async function checkCadence(model) {
          const walk = 'Walk · '+model.steps.map(step => ['CENTER','INNER','OUTER'][step]).join(' ');
          for (const panel of ['g','p']) {
            assert.equal(await id('cadenceBoard_'+panel).getAttribute('hidden'), null, 'Echo Cadence is unlocked on panel '+panel);
            assert.equal(await id('cadenceFig_'+panel).locator('header span').textContent(), walk, 'Echo Cadence header names the recorded walk');
            const cards = id('cadenceFig_'+panel).locator('.scoda-card');
            assert.equal(await cards.count(), 3, 'Echo Cadence shows three beat cards');
            assert.equal(await id('cadenceFig_'+panel).locator('.scoda-card[aria-current=step]').count(), 1, 'Exactly one cadence card is current');
            for (let beat = 0; beat < 3; beat++) {
              const want = expectedCadenceCard(model, beat);
              const seen = await cards.nth(beat).evaluate(el => {
                const icon = el.querySelector('.scoda-title .scoda-icon'), style = getComputedStyle(el);
                const marks = [...el.querySelectorAll('.scoda-node i')];
                return {
                  beat: el.dataset.beat,
                  title: el.querySelector('.scoda-title').textContent.slice(icon.textContent.length),
                  icon: icon.textContent, iconHidden: icon.getAttribute('aria-hidden'),
                  state: el.dataset.state, current: el.getAttribute('aria-current'), tabindex: el.getAttribute('tabindex'),
                  role: el.getAttribute('role'), label: el.getAttribute('aria-label'),
                  shapes: marks.map(i => i.textContent), marksHidden: marks.every(i => i.getAttribute('aria-hidden') === 'true'),
                  roles: [...el.querySelectorAll('.scoda-node')].map(n => n.dataset.role),
                  labels: [...el.querySelectorAll('.scoda-node b')].map(b => b.textContent),
                  bridges: [...el.querySelectorAll('.scoda-bridge')].map(b => b.textContent+'|'+b.getAttribute('aria-hidden')),
                  badge: el.querySelector('.scoda-badge').textContent,
                  border: style.borderTopStyle+' '+style.borderTopWidth,
                  columns: getComputedStyle(el.parentElement).gridTemplateColumns.trim().split(/\s+/).length,
                  row: el.parentElement.children[0].getBoundingClientRect().top === el.getBoundingClientRect().top
                };
              });
              const where = panel+' cadence card '+(beat+1);
              assert.equal(seen.beat, String(beat), where+' data-beat');
              assert.equal(seen.title, want.title, where);
              assert.equal(seen.icon, want.icon, where+' header icon');
              assert.equal(seen.iconHidden, 'true');
              assert.equal(seen.state, want.status, where+' state');
              assert.equal(seen.current, want.status === 'active' ? 'step' : null, where+' aria-current');
              assert.equal(seen.tabindex, '0');
              assert.equal(seen.role, 'button');
              assert.equal(seen.border, want.border, where+' border');
              assert.equal(seen.columns, 3, 'Cadence cards sit in three columns');
              assert(seen.row, 'The three cadence cards sit side by side');
              assert.deepEqual(seen.shapes, want.shapes, where+' node shapes '+JSON.stringify([seen.shapes, want.shapes]));
              assert(seen.marksHidden, 'Node shapes are decorative');
              assert.deepEqual(seen.roles, want.center ? ['center'] : ['lead','partner'], 'Lead sits left of partner');
              assert.deepEqual(seen.labels.map(sortChords), want.labels, where+' pick:pitch '+JSON.stringify([seen.labels, want.labels]));
              assert.deepEqual(seen.bridges, want.bridge ? ['═══|true'] : [], where+' bridge');
              assert.equal(seen.badge, want.badge, where+' badge');
              assert.equal(sortChords(seen.label), sortChords(want.title+'. '+want.summary), where+' accessible label');
            }
          }
        }
        async function readCadenceCard(model, side, beat, keyName) {
          const card = id('cadenceFig_'+side).locator('.scoda-card').nth(beat);
          if (touch) await tap(card);
          else await card.press(keyName);
          assert.deepEqual(await tones(), [], 'Reading a cadence card plays nothing');
          const want = sortChords(expectedCadenceCard(model, beat).summary);
          for (const panel of ['g','p']) {
            assert.equal(await id('cadenceStatus_'+panel).getAttribute('role'), 'status', 'cadenceStatus_'+panel+' has role=status');
            assert.equal(await id('cadenceStatus_'+panel).getAttribute('aria-atomic'), 'true', 'cadenceStatus_'+panel+' has aria-atomic=true');
            assert.equal(sortChords(await id('cadenceStatus_'+panel).textContent()), want);
            assert.equal(await id('cadenceFig_'+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-beat'),
              String(model.index), 'Reading a cadence card does not advance the beat');
          }
          if (!touch) {
            const ring = await card.evaluate(el => {
              const s = getComputedStyle(el);
              return [document.activeElement === el, s.outlineStyle, s.outlineWidth, s.outlineColor];
            });
            assert.deepEqual(ring, [true, 'solid', '3px', 'rgb(255, 255, 255)'], 'A focused cadence card shows a high-contrast white ring');
          }
        }
        async function stepCadence(model, accent, side) {
          const beat = model.index, step = model.steps[beat], fold = 2 - step;
          const lead = model.order[fold], partner = model.order[4 - fold], center = lead === partner;
          const recordedBoth = center ? false : model.modes[step - 1];
          const both = center ? false : accent ? true : recordedBoth;
          const expected = [...new Set([...model.recorded[lead], ...(both ? model.recorded[partner] : [])])].sort((a,b)=>a-b);
          const result = await musicInput('cadence', accent ? 'Accent' : 'Kept', side);
          if (expected.length) checkChord(result, expected);
          else assert.deepEqual(result, [], 'A cadence rest stays silent');
          const partnerOnly = center ? [] : model.recorded[partner].filter(hz => !model.recorded[lead].includes(hz));
          if (!center && !both && partnerOnly.length) {
            assert(frequencies(result).every(hz => !partnerOnly.includes(hz)), 'A kept Solo cadence beat never leaks its partner');
            checkedCadenceSoloNonLeak = true;
          }
          if (!center && accent && !recordedBoth && partnerOnly.length) {
            assert(partnerOnly.every(hz => frequencies(result).includes(hz)), 'Accent pair adds the Solo partner');
            checkedCadenceAccentOverride = true;
          }
          if (center && accent) checkedCadenceAccentCenter = true;
          const unison = both && sameTones(model.names[lead], model.names[partner]);
          heardCadenceUnison ||= unison;
          if (accent && unison) heardCadenceAccentUnison = true;
          if (accent && !center && !model.recorded[lead].length && !model.recorded[partner].length) checkedCadenceRestPairAccent = true;
          const modesBefore = model.modes.slice();
          if (beat === 0 && model.history[0]) model.history = [null, null, null];
          model.history[beat] = {both, action: accent ? 'Accent' : 'Kept', unison};
          if (beat === 0) model.passModes = [];
          model.passModes.push(both);
          const unlockedRefrain = beat === 2 && model.passModes.length === 3;
          if (unlockedRefrain) {
            refrainModel = {
              order: model.order.slice(),
              steps: model.steps.slice().reverse(),
              modes: model.passModes.slice().reverse(),
              recorded: model.recorded,
              names: model.names,
              history: [null, null, null],
              index: 0
            };
            refrainPasses.push({steps: refrainModel.steps.slice(), modes: refrainModel.modes.slice()});
            model.passModes = [];
          }
          model.index = (beat + 1) % 3;
          const played = expectedCadenceCard({...model, index: -1}, beat).summary;
          for (const panel of ['g','p']) {
            const cue = await id('cadenceStatus_'+panel).textContent();
            assert(sortChords(cue).endsWith(sortChords(played)), cue+' / '+played);
          }
          await checkCadence(model);
          assert.deepEqual(model.modes, modesBefore, 'Accent never changes the recorded cadence modes');
          await readCadenceCard(model, side, (beat + 2) % 3, beat % 2 ? 'Space' : 'Enter');
          if (unlockedRefrain) {
            for (const panel of ['g','p']) {
              assert.equal(await id('refrainStatus_'+panel).textContent(), 'Beat 1 ready. Play refrain or hush pair.');
            }
            await checkRefrain(refrainModel);
            await readRefrainCard(refrainModel, side, 2, 'Enter');
            if (pivotModel) await checkPivot(pivotModel);
            if (!checkedRefrainGuest) {
              checkedRefrainGuest = true;
              const guest = await page.context().newPage();
              try {
                await guest.goto(url);
                assert.equal(await guest.locator('#refrainBoard_p').getAttribute('hidden'), '', 'A second same-origin page starts with Cadence Refrain hidden');
                assert(await guest.locator('#refrainBoard_p').isHidden(), 'Guest page cannot see active Cadence Refrain session');
              } finally {
                await guest.close();
              }
            }
          } else if (refrainModel) {
            await checkRefrain(refrainModel);
          } else {
            for (const panel of ['g','p']) assert(await id('refrainBoard_'+panel).isHidden(), 'Cadence Refrain waits for beat 3 of Echo Cadence');
          }
          return result;
        }
        function expectedRefrainCard(model, slot) {
          const step = model.steps[slot], fold = 2 - step;
          const lead = model.order[fold], partner = model.order[4 - fold], center = lead === partner;
          const status = slot === model.index ? 'active' : model.history[slot] ? 'done' : 'upcoming';
          const entry = status === 'done' ? model.history[slot] : null;
          const one = 'Pick '+(lead+1)+' '+pickLabel(model,lead), two = one+' and Pick '+(partner+1)+' '+pickLabel(model,partner);
          const recordedBoth = center ? false : model.modes[slot];
          const shownBoth = center ? false : entry ? entry.both : recordedBoth;
          const shownUnison = shownBoth && sameTones(model.names[lead], model.names[partner]);
          const word = !shownBoth ? 'Lead only' : shownUnison ? 'Unison' : 'Both';
          const head = 'Beat '+(slot+1)+' '+(entry ? 'played' : status)+': '+['Center','Inner pair','Outer pair'][step]+', ';
          const summary = center ? head+(entry ? entry.action+', ' : '')+'Single, '+one+'.'
            : !entry ? head+word+', kept or hushed, '+two+'.'
            : head+entry.action+', '+(shownBoth ? word+', '+two : 'Lead only, '+one)+'.';
          const rest = i => !model.names[i].length;
          return {
            status, center, bridge: shownBoth,
            title: (slot+1)+'. '+['CENTER','INNER','OUTER'][step],
            icon: {done:'✓', active:'▶', upcoming:''}[status],
            border: {done:'solid 1px', active:'double 4px', upcoming:'dotted 1px'}[status],
            summary,
            badge: center ? 'CENTER 1×' : !shownBoth ? 'LEAD 1×' : shownUnison ? 'UNISON 1×' : 'BOTH 2×',
            shapes: center ? [rest(lead) ? '◇' : '▶●◀'] : [rest(lead) ? '◇' : '●', rest(partner) ? '◇' : shownBoth ? '●' : '○'],
            labels: (center ? [lead] : [lead, partner]).map(i => sortChords((i+1)+':'+pickLabel(model,i)))
          };
        }
        async function checkRefrain(model) {
          const ret = 'Return · '+model.steps.map(step => ['CENTER','INNER','OUTER'][step]).join(' ');
          for (const panel of ['g','p']) {
            assert.equal(await id('refrainBoard_'+panel).getAttribute('hidden'), null, 'Cadence Refrain is unlocked on panel '+panel);
            assert.equal(await id('refrainFig_'+panel).locator('header span').textContent(), ret, 'Cadence Refrain header names the reversed return');
            const cards = id('refrainFig_'+panel).locator('.scoda-card');
            assert.equal(await cards.count(), 3, 'Cadence Refrain shows three beat cards');
            assert.equal(await id('refrainFig_'+panel).locator('.scoda-card[aria-current=step]').count(), 1, 'Exactly one refrain card is current');
            for (let slot = 0; slot < 3; slot++) {
              const want = expectedRefrainCard(model, slot);
              const seen = await cards.nth(slot).evaluate(el => {
                const icon = el.querySelector('.scoda-title .scoda-icon'), style = getComputedStyle(el);
                const marks = [...el.querySelectorAll('.scoda-node i')];
                return {
                  slot: el.dataset.slot,
                  title: el.querySelector('.scoda-title').textContent.slice(icon.textContent.length),
                  icon: icon.textContent, iconHidden: icon.getAttribute('aria-hidden'),
                  state: el.dataset.state, current: el.getAttribute('aria-current'), tabindex: el.getAttribute('tabindex'),
                  role: el.getAttribute('role'), label: el.getAttribute('aria-label'),
                  shapes: marks.map(i => i.textContent), marksHidden: marks.every(i => i.getAttribute('aria-hidden') === 'true'),
                  roles: [...el.querySelectorAll('.scoda-node')].map(n => n.dataset.role),
                  labels: [...el.querySelectorAll('.scoda-node b')].map(b => b.textContent),
                  bridges: [...el.querySelectorAll('.scoda-bridge')].map(b => b.textContent+'|'+b.getAttribute('aria-hidden')),
                  badge: el.querySelector('.scoda-badge').textContent,
                  border: style.borderTopStyle+' '+style.borderTopWidth,
                  columns: getComputedStyle(el.parentElement).gridTemplateColumns.trim().split(/\s+/).length,
                  row: el.parentElement.children[0].getBoundingClientRect().top === el.getBoundingClientRect().top
                };
              });
              const where = panel+' refrain card '+(slot+1);
              assert.equal(seen.slot, String(slot), where+' data-slot');
              assert.equal(seen.title, want.title, where);
              assert.equal(seen.icon, want.icon, where+' header icon');
              assert.equal(seen.iconHidden, 'true');
              assert.equal(seen.state, want.status, where+' state');
              assert.equal(seen.current, want.status === 'active' ? 'step' : null, where+' aria-current');
              assert.equal(seen.tabindex, '0');
              assert.equal(seen.role, 'button');
              assert.equal(seen.border, want.border, where+' border');
              assert.equal(seen.columns, 3, 'Refrain cards sit in three columns');
              assert(seen.row, 'The three refrain cards sit side by side');
              assert.deepEqual(seen.shapes, want.shapes, where+' node shapes '+JSON.stringify([seen.shapes, want.shapes]));
              assert(seen.marksHidden, 'Node shapes are decorative');
              assert.deepEqual(seen.roles, want.center ? ['center'] : ['lead','partner'], 'Lead sits left of partner');
              assert.deepEqual(seen.labels.map(sortChords), want.labels, where+' pick:pitch '+JSON.stringify([seen.labels, want.labels]));
              assert.deepEqual(seen.bridges, want.bridge ? ['═══|true'] : [], where+' bridge');
              assert.equal(seen.badge, want.badge, where+' badge');
              assert.equal(sortChords(seen.label), sortChords(want.title+'. '+want.summary), where+' accessible label');
            }
          }
        }
        async function readRefrainCard(model, side, slot, keyName) {
          const card = id('refrainFig_'+side).locator('.scoda-card').nth(slot);
          if (touch) await tap(card);
          else await card.press(keyName);
          assert.deepEqual(await tones(), [], 'Reading a refrain card plays nothing');
          const want = sortChords(expectedRefrainCard(model, slot).summary);
          for (const panel of ['g','p']) {
            assert.equal(await id('refrainStatus_'+panel).getAttribute('role'), 'status', 'refrainStatus_'+panel+' has role=status');
            assert.equal(await id('refrainStatus_'+panel).getAttribute('aria-atomic'), 'true', 'refrainStatus_'+panel+' has aria-atomic=true');
            assert.equal(sortChords(await id('refrainStatus_'+panel).textContent()), want);
            assert.equal(await id('refrainFig_'+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-slot'),
              String(model.index), 'Reading a refrain card does not advance the beat');
          }
          if (!touch) {
            const ring = await card.evaluate(el => {
              const s = getComputedStyle(el);
              return [document.activeElement === el, s.outlineStyle, s.outlineWidth, s.outlineColor];
            });
            assert.deepEqual(ring, [true, 'solid', '3px', 'rgb(255, 255, 255)'], 'A focused refrain card shows a high-contrast white ring');
          }
        }
        async function stepRefrain(model, hushed, side) {
          const slot = model.index, step = model.steps[slot], fold = 2 - step;
          const lead = model.order[fold], partner = model.order[4 - fold], center = lead === partner;
          const recordedBoth = center ? false : model.modes[slot];
          const both = center ? false : hushed ? false : recordedBoth;
          const expected = [...new Set([...model.recorded[lead], ...(both ? model.recorded[partner] : [])])].sort((a,b)=>a-b);
          const result = await musicInput('refrain', hushed ? 'Hush' : 'Kept', side);
          if (expected.length) checkChord(result, expected);
          else assert.deepEqual(result, [], 'A refrain rest stays silent');
          const partnerOnly = center ? [] : model.recorded[partner].filter(hz => !model.recorded[lead].includes(hz));
          if (!center && hushed && recordedBoth && partnerOnly.length) {
            assert(frequencies(result).every(hz => !partnerOnly.includes(hz)), 'Hush pair drops partner-only pitches');
            checkedRefrainHushDrop = true;
          }
          if (!center && !hushed && recordedBoth && partnerOnly.length && checkedRefrainHushDrop) {
            assert(partnerOnly.every(hz => frequencies(result).includes(hz)), 'Next Kept refrain restores partner-only pitches after Hush');
            checkedRefrainHushNonMutate = true;
          }
          if (center && hushed) checkedRefrainHushCenter = true;
          const unison = both && sameTones(model.names[lead], model.names[partner]);
          heardRefrainUnison ||= unison;
          const modesBefore = model.modes.slice();
          if (slot === 0 && model.history[0]) model.history = [null, null, null];
          model.history[slot] = {both, action: hushed ? 'Hushed' : 'Kept', unison};
          if (slot === 0) model.passModes = [];
          model.passModes.push(both);
          const unlockedPivot = slot === 2 && model.passModes.length === 3;
          if (unlockedPivot) {
            pivotModel = {
              order: model.order.slice(),
              steps: model.steps.slice(),
              modes: model.passModes.slice(),
              passVoices: [],
              recorded: model.recorded,
              names: model.names,
              history: [null, null, null],
              index: 0
            };
            pivotPasses.push({steps: pivotModel.steps.slice(), modes: pivotModel.modes.slice()});
            model.passModes = [];
          }
          model.index = (slot + 1) % 3;
          const played = expectedRefrainCard({...model, index: -1}, slot).summary;
          for (const panel of ['g','p']) {
            const cue = await id('refrainStatus_'+panel).textContent();
            assert(sortChords(cue).endsWith(sortChords(played)), cue+' / '+played);
          }
          await checkRefrain(model);
          assert.deepEqual(model.modes, modesBefore, 'Hush never mutates recorded per-beat refrain modes');
          await readRefrainCard(model, side, (slot + 2) % 3, slot % 2 ? 'Space' : 'Enter');
          if (unlockedPivot) {
            for (const panel of ['g','p']) {
              assert.equal(await id('pivotStatus_'+panel).textContent(), 'Beat 1 ready. Play pivot or pivot partner.');
            }
            await checkPivot(pivotModel);
            await readPivotCard(pivotModel, side, 2, 'Enter');
            if (!checkedPivotGuest) {
              checkedPivotGuest = true;
              const guest = await page.context().newPage();
              try {
                await guest.goto(url);
                assert.equal(await guest.locator('#pivotBoard_p').getAttribute('hidden'), '', 'A second same-origin page starts with Refrain Pivot hidden');
                assert(await guest.locator('#pivotBoard_p').isHidden(), 'Guest page cannot see active Refrain Pivot session');
              } finally {
                await guest.close();
              }
            }
          } else if (pivotModel) {
            await checkPivot(pivotModel);
          } else {
            for (const panel of ['g','p']) assert(await id('pivotBoard_'+panel).isHidden(), 'Refrain Pivot waits for beat 3 of Cadence Refrain');
          }
          return result;
        }
        function expectedPivotCard(model, slot) {
          const step = model.steps[slot], fold = 2 - step;
          const lead = model.order[fold], partner = model.order[4 - fold], center = lead === partner;
          const status = slot === model.index ? 'active' : model.history[slot] ? 'done' : 'upcoming';
          const entry = status === 'done' ? model.history[slot] : null;
          const one = 'Pick '+(lead+1)+' '+pickLabel(model,lead), secondOne = 'Pick '+(partner+1)+' '+pickLabel(model,partner);
          const two = one+' and '+secondOne;
          const recordedBoth = center ? false : model.modes[slot];
          const partnerOnly = !center && !!entry?.partnerOnly;
          const shownBoth = center || partnerOnly ? false : entry ? entry.both : recordedBoth;
          const shownUnison = shownBoth && sameTones(model.names[lead], model.names[partner]);
          const word = !shownBoth ? 'Lead only' : shownUnison ? 'Unison' : 'Both';
          const head = 'Beat '+(slot+1)+' '+(entry ? 'played' : status)+': '+['Center','Inner pair','Outer pair'][step]+', ';
          const summary = center ? head+(entry ? entry.action+', ' : '')+'Single, '+one+'.'
            : !entry ? head+word+', kept or pivot, '+two+'.'
            : head+entry.action+', '+(partnerOnly ? 'Partner only, '+secondOne : shownBoth ? word+', '+two : 'Lead only, '+one)+'.';
          const rest = i => !model.names[i].length;
          return {
            status, center, bridge: shownBoth,
            title: (slot+1)+'. '+['CENTER','INNER','OUTER'][step],
            icon: {done:'✓', active:'▶', upcoming:''}[status],
            border: {done:'solid 1px', active:'double 4px', upcoming:'dotted 1px'}[status],
            summary,
            badge: center ? 'CENTER 1×' : partnerOnly ? 'PARTNER 1×' : !shownBoth ? 'LEAD 1×' : shownUnison ? 'UNISON 1×' : 'BOTH 2×',
            shapes: center ? [rest(lead) ? '◇' : '▶●◀'] : [rest(lead) ? '◇' : partnerOnly ? '○' : '●', rest(partner) ? '◇' : (shownBoth || partnerOnly) ? '●' : '○'],
            labels: (center ? [lead] : [lead, partner]).map(i => sortChords((i+1)+':'+pickLabel(model,i)))
          };
        }
        async function checkPivot(model) {
          const ret = 'Pivot · '+model.steps.map(step => ['CENTER','INNER','OUTER'][step]).join(' ');
          for (const panel of ['g','p']) {
            assert.equal(await id('pivotBoard_'+panel).getAttribute('hidden'), null, 'Refrain Pivot is unlocked on panel '+panel);
            assert.equal(await id('pivotFig_'+panel).locator('header span').textContent(), ret, 'Refrain Pivot header names the pivot pass');
            const cards = id('pivotFig_'+panel).locator('.scoda-card');
            assert.equal(await cards.count(), 3, 'Refrain Pivot shows three beat cards');
            assert.equal(await id('pivotFig_'+panel).locator('.scoda-card[aria-current=step]').count(), 1, 'Exactly one pivot card is current');
            for (let slot = 0; slot < 3; slot++) {
              const want = expectedPivotCard(model, slot);
              const seen = await cards.nth(slot).evaluate(el => {
                const icon = el.querySelector('.scoda-title .scoda-icon'), style = getComputedStyle(el);
                const marks = [...el.querySelectorAll('.scoda-node i')];
                return {
                  slot: el.dataset.slot,
                  title: el.querySelector('.scoda-title').textContent.slice(icon.textContent.length),
                  icon: icon.textContent, iconHidden: icon.getAttribute('aria-hidden'),
                  state: el.dataset.state, current: el.getAttribute('aria-current'), tabindex: el.getAttribute('tabindex'),
                  role: el.getAttribute('role'), label: el.getAttribute('aria-label'),
                  shapes: marks.map(i => i.textContent), marksHidden: marks.every(i => i.getAttribute('aria-hidden') === 'true'),
                  roles: [...el.querySelectorAll('.scoda-node')].map(n => n.dataset.role),
                  labels: [...el.querySelectorAll('.scoda-node b')].map(b => b.textContent),
                  bridges: [...el.querySelectorAll('.scoda-bridge')].map(b => b.textContent+'|'+b.getAttribute('aria-hidden')),
                  badge: el.querySelector('.scoda-badge').textContent,
                  border: style.borderTopStyle+' '+style.borderTopWidth,
                  columns: getComputedStyle(el.parentElement).gridTemplateColumns.trim().split(/\s+/).length,
                  row: el.parentElement.children[0].getBoundingClientRect().top === el.getBoundingClientRect().top
                };
              });
              const where = panel+' pivot card '+(slot+1);
              assert.equal(seen.slot, String(slot), where+' data-slot');
              assert.equal(seen.title, want.title, where);
              assert.equal(seen.icon, want.icon, where+' header icon');
              assert.equal(seen.iconHidden, 'true');
              assert.equal(seen.state, want.status, where+' state');
              assert.equal(seen.current, want.status === 'active' ? 'step' : null, where+' aria-current');
              assert.equal(seen.tabindex, '0');
              assert.equal(seen.role, 'button');
              assert.equal(seen.border, want.border, where+' border');
              assert.equal(seen.columns, 3, 'Pivot cards sit in three columns');
              assert(seen.row, 'The three pivot cards sit side by side');
              assert.deepEqual(seen.shapes, want.shapes, where+' node shapes '+JSON.stringify([seen.shapes, want.shapes]));
              assert(seen.marksHidden, 'Node shapes are decorative');
              assert.deepEqual(seen.roles, want.center ? ['center'] : ['lead','partner'], 'Lead sits left of partner');
              assert.deepEqual(seen.labels.map(sortChords), want.labels, where+' pick:pitch '+JSON.stringify([seen.labels, want.labels]));
              assert.deepEqual(seen.bridges, want.bridge ? ['═══|true'] : [], where+' bridge');
              assert.equal(seen.badge, want.badge, where+' badge');
              assert.equal(sortChords(seen.label), sortChords(want.title+'. '+want.summary), where+' accessible label');
            }
          }
        }
        async function readPivotCard(model, side, slot, keyName) {
          const card = id('pivotFig_'+side).locator('.scoda-card').nth(slot);
          if (touch) await tap(card);
          else await card.press(keyName);
          assert.deepEqual(await tones(), [], 'Reading a pivot card plays nothing');
          const want = sortChords(expectedPivotCard(model, slot).summary);
          for (const panel of ['g','p']) {
            assert.equal(await id('pivotStatus_'+panel).getAttribute('role'), 'status', 'pivotStatus_'+panel+' has role=status');
            assert.equal(await id('pivotStatus_'+panel).getAttribute('aria-atomic'), 'true', 'pivotStatus_'+panel+' has aria-atomic=true');
            assert.equal(sortChords(await id('pivotStatus_'+panel).textContent()), want);
            assert.equal(await id('pivotFig_'+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-slot'),
              String(model.index), 'Reading a pivot card does not advance the beat');
          }
          if (!touch) {
            const ring = await card.evaluate(el => {
              const s = getComputedStyle(el);
              return [document.activeElement === el, s.outlineStyle, s.outlineWidth, s.outlineColor];
            });
            assert.deepEqual(ring, [true, 'solid', '3px', 'rgb(255, 255, 255)'], 'A focused pivot card shows a high-contrast white ring');
          }
        }
        async function stepPivot(model, pivotPartner, side) {
          const slot = model.index, step = model.steps[slot], fold = 2 - step;
          const lead = model.order[fold], partner = model.order[4 - fold], center = lead === partner;
          const partnerOnly = !center && pivotPartner;
          const recordedBoth = center ? false : model.modes[slot];
          const both = !center && !pivotPartner && recordedBoth;
          const activeTones = partnerOnly ? model.recorded[partner] : model.recorded[lead];
          const expected = [...new Set([...activeTones, ...(both ? model.recorded[partner] : [])])].sort((a,b)=>a-b);
          const result = await musicInput('pivot', pivotPartner ? 'Partner' : 'Kept', side);
          if (expected.length) checkChord(result, expected);
          else assert.deepEqual(result, [], 'A pivot rest stays silent');
          const leadOnly = center ? [] : model.recorded[lead].filter(hz => !model.recorded[partner].includes(hz));
          const partnerOnlyHz = center ? [] : model.recorded[partner].filter(hz => !model.recorded[lead].includes(hz));
          if (!center && partnerOnly && model.recorded[partner].length === 0 && model.recorded[lead].length > 0) {
            testedPivotRestPartner = true;
          }
          if (center && model.recorded[lead].length === 0) testedPivotRestCenter = true;
          if (!center && partnerOnly && recordedBoth && leadOnly.length) {
            assert(frequencies(result).every(hz => !leadOnly.includes(hz)), 'Pivot partner drops lead-only pitches');
            assert(model.recorded[partner].every(hz => frequencies(result).includes(hz)), 'Pivot partner keeps partner pitches');
            checkedPivotPartnerIsolation = true;
            if (model.recorded[partner].length > 0) checkedPivotAudiblePartnerIsolation = true;
          }
          if (!center && !pivotPartner && recordedBoth && leadOnly.length && checkedPivotPartnerIsolation) {
            assert(leadOnly.every(hz => frequencies(result).includes(hz)), 'Next Kept pivot restores lead-only pitches after Pivot');
            checkedPivotNonMutate = true;
          }
          if (center && pivotPartner) checkedPivotCenter = true;
          const unison = both && sameTones(model.names[lead], model.names[partner]);
          heardPivotUnison ||= unison;
          const modesBefore = model.modes.slice();
          if (slot === 0 && model.history[0]) model.history = [null, null, null];
          model.history[slot] = {both, partnerOnly, action: pivotPartner ? 'Pivot' : 'Kept', unison};
          if (slot === 0) model.passVoices = [];
          if (!model.passVoices) model.passVoices = [];
          model.passVoices.push(partnerOnly ? 'partner' : both ? 'both' : 'lead');
          const unlockedMirror = slot === 2 && model.passVoices.length === 3;
          if (unlockedMirror) {
            mirrorModel = {
              order: model.order.slice(),
              steps: model.steps.slice(),
              voices: model.passVoices.slice(),
              recorded: model.recorded,
              names: model.names,
              history: [null, null, null],
              index: 0
            };
            mirrorPasses.push({steps: mirrorModel.steps.slice(), voices: mirrorModel.voices.slice()});
            model.passVoices = [];
          }
          model.index = (slot + 1) % 3;
          const played = expectedPivotCard({...model, index: -1}, slot).summary;
          for (const panel of ['g','p']) {
            const cue = await id('pivotStatus_'+panel).textContent();
            assert(sortChords(cue).endsWith(sortChords(played)), cue+' / '+played);
          }
          await checkPivot(model);
          assert.deepEqual(model.modes, modesBefore, 'Pivot never mutates recorded per-beat pivot modes');
          await readPivotCard(model, side, (slot + 2) % 3, slot % 2 ? 'Space' : 'Enter');
          if (unlockedMirror) {
            for (const panel of ['g','p']) {
              assert.equal(await id('mirrorStatus_'+panel).textContent(), 'Beat 1 ready. Play mirror or mirror voice.');
            }
            await checkMirror(mirrorModel);
            await readMirrorCard(mirrorModel, side, 2, 'Enter');
            if (!checkedMirrorGuest) {
              checkedMirrorGuest = true;
              const guest = await page.context().newPage();
              try {
                await guest.goto(url);
                assert.equal(await guest.locator('#mirrorBoard_p').getAttribute('hidden'), '', 'A second same-origin page starts with Pivot Mirror hidden');
                assert(await guest.locator('#mirrorBoard_p').isHidden(), 'Guest page cannot see active Pivot Mirror session');
              } finally {
                await guest.close();
              }
            }
          } else if (mirrorModel) {
            await checkMirror(mirrorModel);
          } else {
            for (const panel of ['g','p']) assert(await id('mirrorBoard_'+panel).isHidden(), 'Pivot Mirror waits for beat 3 of Refrain Pivot');
          }
          if (bloomModel) await checkBloom(bloomModel);
          return result;
        }
        function expectedVoiceCard(model, slot, verb) {
          const step = model.steps[slot], fold = 2 - step;
          const lead = model.order[fold], partner = model.order[4 - fold], center = lead === partner;
          const status = slot === model.index ? 'active' : model.history[slot] ? 'done' : 'upcoming';
          const entry = status === 'done' ? model.history[slot] : null;
          const one = 'Pick '+(lead+1)+' '+pickLabel(model,lead), secondOne = 'Pick '+(partner+1)+' '+pickLabel(model,partner);
          const two = one+' and '+secondOne;
          const recVoice = model.voices[slot];
          const partnerOnly = !center && (entry ? !!entry.partnerOnly : recVoice === 'partner');
          const shownBoth = !center && !partnerOnly && (entry ? !!entry.both : recVoice === 'both');
          const shownUnison = shownBoth && sameTones(model.names[lead], model.names[partner]);
          const word = partnerOnly ? 'Partner only' : !shownBoth ? 'Lead only' : shownUnison ? 'Unison' : 'Both';
          const head = 'Beat '+(slot+1)+' '+(entry ? 'played' : status)+': '+['Center','Inner pair','Outer pair'][step]+', ';
          const summary = center ? head+(entry ? entry.action+', ' : '')+'Single, '+one+'.'
            : !entry ? head+word+', kept or '+verb+', '+two+'.'
            : head+entry.action+', '+(partnerOnly ? 'Partner only, '+secondOne : shownBoth ? word+', '+two : 'Lead only, '+one)+'.';
          const rest = i => !model.names[i].length;
          return {
            status, center, bridge: shownBoth,
            title: (slot+1)+'. '+['CENTER','INNER','OUTER'][step],
            icon: {done:'✓', active:'▶', upcoming:''}[status],
            border: {done:'solid 1px', active:'double 4px', upcoming:'dotted 1px'}[status],
            summary,
            badge: center ? 'CENTER 1×' : partnerOnly ? 'PARTNER 1×' : !shownBoth ? 'LEAD 1×' : shownUnison ? 'UNISON 1×' : 'BOTH 2×',
            shapes: center ? [rest(lead) ? '◇' : '▶●◀'] : [rest(lead) ? '◇' : partnerOnly ? '○' : '●', rest(partner) ? '◇' : (shownBoth || partnerOnly) ? '●' : '○'],
            labels: (center ? [lead] : [lead, partner]).map(i => sortChords((i+1)+':'+pickLabel(model,i)))
          };
        }
        async function checkVoiceBoard(model, cfg) {
          const ret = cfg.subLabel+' · '+model.steps.map(step => ['CENTER','INNER','OUTER'][step]).join(' ');
          for (const panel of ['g','p']) {
            assert.equal(await id(cfg.board+panel).getAttribute('hidden'), null, cfg.title+' is unlocked on panel '+panel);
            assert.equal(await id(cfg.fig+panel).locator('header span').textContent(), ret, cfg.title+' header names the pass');
            const cards = id(cfg.fig+panel).locator('.scoda-card');
            assert.equal(await cards.count(), 3, cfg.title+' shows three beat cards');
            assert.equal(await id(cfg.fig+panel).locator('.scoda-card[aria-current=step]').count(), 1, 'Exactly one '+cfg.verb+' card is current');
            for (let slot = 0; slot < 3; slot++) {
              const want = expectedVoiceCard(model, slot, cfg.verb);
              if (!model.history[slot] && want.badge === 'PARTNER 1×') cfg.onUpcomingPartner();
              const seen = await cards.nth(slot).evaluate(el => {
                const icon = el.querySelector('.scoda-title .scoda-icon'), style = getComputedStyle(el);
                const marks = [...el.querySelectorAll('.scoda-node i')];
                return {
                  slot: el.dataset.slot,
                  title: el.querySelector('.scoda-title').textContent.slice(icon.textContent.length),
                  icon: icon.textContent, iconHidden: icon.getAttribute('aria-hidden'),
                  state: el.dataset.state, current: el.getAttribute('aria-current'), tabindex: el.getAttribute('tabindex'),
                  role: el.getAttribute('role'), label: el.getAttribute('aria-label'),
                  shapes: marks.map(i => i.textContent), marksHidden: marks.every(i => i.getAttribute('aria-hidden') === 'true'),
                  roles: [...el.querySelectorAll('.scoda-node')].map(n => n.dataset.role),
                  labels: [...el.querySelectorAll('.scoda-node b')].map(b => b.textContent),
                  bridges: [...el.querySelectorAll('.scoda-bridge')].map(b => b.textContent+'|'+b.getAttribute('aria-hidden')),
                  badge: el.querySelector('.scoda-badge').textContent,
                  border: style.borderTopStyle+' '+style.borderTopWidth,
                  columns: getComputedStyle(el.parentElement).gridTemplateColumns.trim().split(/\s+/).length,
                  row: el.parentElement.children[0].getBoundingClientRect().top === el.getBoundingClientRect().top
                };
              });
              const where = panel+' '+cfg.verb+' card '+(slot+1);
              assert.equal(seen.slot, String(slot), where+' data-slot');
              assert.equal(seen.title, want.title, where);
              assert.equal(seen.icon, want.icon, where+' header icon');
              assert.equal(seen.iconHidden, 'true');
              assert.equal(seen.state, want.status, where+' state');
              assert.equal(seen.current, want.status === 'active' ? 'step' : null, where+' aria-current');
              assert.equal(seen.tabindex, '0');
              assert.equal(seen.role, 'button');
              assert.equal(seen.border, want.border, where+' border');
              assert.equal(seen.columns, 3, cfg.title+' cards sit in three columns');
              assert(seen.row, 'The three '+cfg.verb+' cards sit side by side');
              assert.deepEqual(seen.shapes, want.shapes, where+' node shapes '+JSON.stringify([seen.shapes, want.shapes]));
              assert(seen.marksHidden, 'Node shapes are decorative');
              assert.deepEqual(seen.roles, want.center ? ['center'] : ['lead','partner'], 'Lead sits left of partner');
              assert.deepEqual(seen.labels.map(sortChords), want.labels, where+' pick:pitch '+JSON.stringify([seen.labels, want.labels]));
              assert.deepEqual(seen.bridges, want.bridge ? ['═══|true'] : [], where+' bridge');
              assert.equal(seen.badge, want.badge, where+' badge');
              assert.equal(sortChords(seen.label), sortChords(want.title+'. '+want.summary), where+' accessible label');
            }
          }
        }
        async function readVoiceCard(model, cfg, side, slot, keyName) {
          const card = id(cfg.fig+side).locator('.scoda-card').nth(slot);
          if (touch) await tap(card);
          else await card.press(keyName);
          assert.deepEqual(await tones(), [], 'Reading a '+cfg.verb+' card plays nothing');
          const want = sortChords(expectedVoiceCard(model, slot, cfg.verb).summary);
          for (const panel of ['g','p']) {
            assert.equal(await id(cfg.status+panel).getAttribute('role'), 'status', cfg.status+panel+' has role=status');
            assert.equal(await id(cfg.status+panel).getAttribute('aria-atomic'), 'true', cfg.status+panel+' has aria-atomic=true');
            assert.equal(sortChords(await id(cfg.status+panel).textContent()), want);
            assert.equal(await id(cfg.fig+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-slot'),
              String(model.index), 'Reading a '+cfg.verb+' card does not advance the beat');
          }
          if (!touch) {
            const ring = await card.evaluate(el => {
              const s = getComputedStyle(el);
              return [document.activeElement === el, s.outlineStyle, s.outlineWidth, s.outlineColor];
            });
            assert.deepEqual(ring, [true, 'solid', '3px', 'rgb(255, 255, 255)'], 'A focused '+cfg.verb+' card shows a high-contrast white ring');
          }
        }
        const MIRROR_CFG = {board: 'mirrorBoard_', fig: 'mirrorFig_', status: 'mirrorStatus_', title: 'Pivot Mirror', subLabel: 'Mirror', verb: 'mirror', onUpcomingPartner: () => { checkedMirrorUpcomingPartner = true; }};
        const BLOOM_CFG = {board: 'bloomBoard_', fig: 'bloomFig_', status: 'bloomStatus_', title: 'Mirror Bloom', subLabel: 'Bloom', verb: 'bloom', onUpcomingPartner: () => { checkedBloomUpcomingPartner = true; }};
        const SPIRAL_CFG = {board: 'spiralBoard_', fig: 'spiralFig_', status: 'spiralStatus_', title: 'Bloom Spiral', subLabel: 'Spiral', verb: 'spiral', onUpcomingPartner: () => { checkedSpiralUpcomingPartner = true; }};
        const CREST_CFG = {board: 'crestBoard_', fig: 'crestFig_', status: 'crestStatus_', title: 'Spiral Crest', subLabel: 'Crest', verb: 'crest', onUpcomingPartner: () => { checkedCrestUpcomingPartner = true; }};
        const TIDE_CFG = {board: 'tideBoard_', fig: 'tideFig_', status: 'tideStatus_', title: 'Crest Tide', subLabel: 'Tide', verb: 'tide', onUpcomingPartner: () => { checkedTideUpcomingPartner = true; }};
        const expectedMirrorCard = (model, slot) => expectedVoiceCard(model, slot, 'mirror');
        const checkMirror = model => checkVoiceBoard(model, MIRROR_CFG);
        const readMirrorCard = (model, side, slot, keyName) => readVoiceCard(model, MIRROR_CFG, side, slot, keyName);
        const checkBloom = model => checkVoiceBoard(model, BLOOM_CFG);
        const readBloomCard = (model, side, slot, keyName) => readVoiceCard(model, BLOOM_CFG, side, slot, keyName);
        const checkSpiral = model => checkVoiceBoard(model, SPIRAL_CFG);
        const readSpiralCard = (model, side, slot, keyName) => readVoiceCard(model, SPIRAL_CFG, side, slot, keyName);
        const checkCrest = model => checkVoiceBoard(model, CREST_CFG);
        const readCrestCard = (model, side, slot, keyName) => readVoiceCard(model, CREST_CFG, side, slot, keyName);
        const checkTide = model => checkVoiceBoard(model, TIDE_CFG);
        const readTideCard = (model, side, slot, keyName) => readVoiceCard(model, TIDE_CFG, side, slot, keyName);
        async function stepMirror(model, swapRole, side) {
          const slot = model.index, step = model.steps[slot], fold = 2 - step;
          const lead = model.order[fold], partner = model.order[4 - fold], center = lead === partner;
          const recVoice = model.voices[slot];
          const playedVoice = center ? 'lead' : swapRole
            ? (recVoice === 'lead' ? 'partner' : recVoice === 'partner' ? 'lead' : 'both')
            : recVoice;
          const partnerOnly = !center && playedVoice === 'partner';
          const both = !center && playedVoice === 'both';
          const activeTones = partnerOnly ? model.recorded[partner] : model.recorded[lead];
          const expected = [...new Set([...activeTones, ...(both ? model.recorded[partner] : [])])].sort((a,b)=>a-b);
          const result = await musicInput('mirror', swapRole ? 'Swap' : 'Kept', side);
          if (expected.length) checkChord(result, expected);
          else assert.deepEqual(result, [], 'A mirror rest stays silent');
          if (center && model.recorded[lead].length === 0) testedMirrorRestCenter = true;
          if (center && swapRole && model.recorded[lead].length > 0) checkedMirrorCenter = true;
          const unison = both && sameTones(model.names[lead], model.names[partner]);
          heardMirrorUnison ||= unison;
          const voicesBefore = model.voices.slice();
          if (slot === 0 && model.history[0]) model.history = [null, null, null];
          model.history[slot] = {both, partnerOnly, action: swapRole ? 'Mirror' : 'Kept', unison};
          if (slot === 0) model.passVoices = [];
          if (!model.passVoices) model.passVoices = [];
          model.passVoices.push(playedVoice);
          const unlockedBloom = slot === 2 && model.passVoices.length === 3;
          if (unlockedBloom) {
            bloomModel = {
              order: model.order.slice(),
              steps: model.steps.slice().reverse(),
              voices: model.passVoices.slice().reverse(),
              passVoices: [],
              recorded: model.recorded,
              names: model.names,
              history: [null, null, null],
              index: 0
            };
            bloomPasses.push({steps: bloomModel.steps.slice(), voices: bloomModel.voices.slice()});
            model.passVoices = [];
          }
          model.index = (slot + 1) % 3;
          const played = expectedMirrorCard({...model, index: -1}, slot).summary;
          for (const panel of ['g','p']) {
            const cue = await id('mirrorStatus_'+panel).textContent();
            assert(sortChords(cue).endsWith(sortChords(played)), cue+' / '+played);
          }
          await checkMirror(model);
          assert.deepEqual(model.voices, voicesBefore, 'Mirror never mutates recorded per-beat mirror voices');
          await readMirrorCard(model, side, (slot + 2) % 3, slot % 2 ? 'Space' : 'Enter');
          if (unlockedBloom) {
            for (const panel of ['g','p']) {
              assert.equal(await id('bloomStatus_'+panel).textContent(), 'Beat 1 ready. Play bloom or bloom voice.');
            }
            await checkBloom(bloomModel);
            await readBloomCard(bloomModel, side, 2, 'Enter');
            if (!checkedBloomGuest) {
              checkedBloomGuest = true;
              const guest = await page.context().newPage();
              try {
                await guest.goto(url);
                assert.equal(await guest.locator('#bloomBoard_p').getAttribute('hidden'), '', 'A second same-origin page starts with Mirror Bloom hidden');
                assert(await guest.locator('#bloomBoard_p').isHidden(), 'Guest page cannot see active Mirror Bloom session');
              } finally {
                await guest.close();
              }
            }
          } else if (bloomModel) {
            await checkBloom(bloomModel);
          } else {
            for (const panel of ['g','p']) assert(await id('bloomBoard_'+panel).isHidden(), 'Mirror Bloom waits for beat 3 of Pivot Mirror');
          }
          if (spiralModel) await checkSpiral(spiralModel);
          return result;
        }
        async function stepBloom(model, cycleRole, side) {
          const slot = model.index, step = model.steps[slot], fold = 2 - step;
          const lead = model.order[fold], partner = model.order[4 - fold], center = lead === partner;
          const recVoice = model.voices[slot];
          const playedVoice = center ? 'lead' : cycleRole
            ? (recVoice === 'lead' ? 'both' : recVoice === 'both' ? 'partner' : 'lead')
            : recVoice;
          const partnerOnly = !center && playedVoice === 'partner';
          const both = !center && playedVoice === 'both';
          const activeTones = partnerOnly ? model.recorded[partner] : model.recorded[lead];
          const expected = [...new Set([...activeTones, ...(both ? model.recorded[partner] : [])])].sort((a,b)=>a-b);
          const result = await musicInput('bloom', cycleRole ? 'Cycle' : 'Kept', side);
          if (expected.length) checkChord(result, expected);
          else assert.deepEqual(result, [], 'A bloom rest stays silent');
          if (center && model.recorded[lead].length === 0) testedBloomRestCenter = true;
          if (center && cycleRole && model.recorded[lead].length > 0) checkedBloomCenter = true;
          const unison = both && sameTones(model.names[lead], model.names[partner]);
          heardBloomUnison ||= unison;
          const voicesBefore = model.voices.slice();
          if (slot === 0 && model.history[0]) model.history = [null, null, null];
          model.history[slot] = {both, partnerOnly, action: cycleRole ? 'Bloom' : 'Kept', unison};
          if (slot === 0) model.passVoices = [];
          if (!model.passVoices) model.passVoices = [];
          model.passVoices.push(playedVoice);
          const unlockedSpiral = slot === 2 && model.passVoices.length === 3;
          if (unlockedSpiral) {
            spiralModel = {
              order: model.order.slice(),
              steps: [model.steps[1], model.steps[2], model.steps[0]],
              voices: [model.passVoices[1], model.passVoices[2], model.passVoices[0]],
              passVoices: [],
              recorded: model.recorded,
              names: model.names,
              history: [null, null, null],
              index: 0
            };
            spiralPasses.push({steps: spiralModel.steps.slice(), voices: spiralModel.voices.slice()});
            model.passVoices = [];
          }
          model.index = (slot + 1) % 3;
          const played = expectedVoiceCard({...model, index: -1}, slot, 'bloom').summary;
          for (const panel of ['g','p']) {
            const cue = await id('bloomStatus_'+panel).textContent();
            assert(sortChords(cue).endsWith(sortChords(played)), cue+' / '+played);
          }
          await checkBloom(model);
          assert.deepEqual(model.voices, voicesBefore, 'Bloom never mutates recorded per-beat bloom voices');
          await readBloomCard(model, side, (slot + 2) % 3, slot % 2 ? 'Space' : 'Enter');
          if (unlockedSpiral) {
            for (const panel of ['g','p']) {
              assert.equal(await id('spiralStatus_'+panel).textContent(), 'Beat 1 ready. Play spiral or spiral voice.');
            }
            await checkSpiral(spiralModel);
            await readSpiralCard(spiralModel, side, 2, 'Enter');
            if (!checkedSpiralGuest) {
              checkedSpiralGuest = true;
              const guest = await page.context().newPage();
              try {
                await guest.goto(url);
                assert.equal(await guest.locator('#spiralBoard_p').getAttribute('hidden'), '', 'A second same-origin page starts with Bloom Spiral hidden');
                assert(await guest.locator('#spiralBoard_p').isHidden(), 'Guest page cannot see active Bloom Spiral session');
              } finally {
                await guest.close();
              }
            }
          } else if (spiralModel) {
            await checkSpiral(spiralModel);
          } else {
            for (const panel of ['g','p']) assert(await id('spiralBoard_'+panel).isHidden(), 'Bloom Spiral waits for beat 3 of Mirror Bloom');
          }
          if (crestModel) await checkCrest(crestModel);
          return result;
        }
        async function stepSpiral(model, cycleRole, side) {
          const slot = model.index, step = model.steps[slot], fold = 2 - step;
          const lead = model.order[fold], partner = model.order[4 - fold], center = lead === partner;
          const recVoice = model.voices[slot];
          const playedVoice = center ? 'lead' : cycleRole
            ? (recVoice === 'lead' ? 'partner' : recVoice === 'partner' ? 'both' : 'lead')
            : recVoice;
          const partnerOnly = !center && playedVoice === 'partner';
          const both = !center && playedVoice === 'both';
          const activeTones = partnerOnly ? model.recorded[partner] : model.recorded[lead];
          const expected = [...new Set([...activeTones, ...(both ? model.recorded[partner] : [])])].sort((a,b)=>a-b);
          const result = await musicInput('spiral', cycleRole ? 'Cycle' : 'Kept', side);
          if (expected.length) checkChord(result, expected);
          else assert.deepEqual(result, [], 'A spiral rest stays silent');
          if (center && model.recorded[lead].length === 0) testedSpiralRestCenter = true;
          if (center && cycleRole && model.recorded[lead].length > 0) checkedSpiralCenter = true;
          const unison = both && sameTones(model.names[lead], model.names[partner]);
          heardSpiralUnison ||= unison;
          const voicesBefore = model.voices.slice();
          if (slot === 0 && model.history[0]) model.history = [null, null, null];
          model.history[slot] = {both, partnerOnly, action: cycleRole ? 'Spiral' : 'Kept', unison};
          if (slot === 0) model.passVoices = [];
          if (!model.passVoices) model.passVoices = [];
          model.passVoices.push(playedVoice);
          const unlockedCrest = slot === 2 && model.passVoices.length === 3;
          if (unlockedCrest) {
            crestModel = {
              order: model.order.slice(),
              steps: [model.steps[2], model.steps[0], model.steps[1]],
              voices: [model.passVoices[2], model.passVoices[0], model.passVoices[1]],
              passVoices: [],
              recorded: model.recorded,
              names: model.names,
              history: [null, null, null],
              index: 0
            };
            crestPasses.push({steps: crestModel.steps.slice(), voices: crestModel.voices.slice()});
            model.passVoices = [];
          }
          model.index = (slot + 1) % 3;
          const played = expectedVoiceCard({...model, index: -1}, slot, 'spiral').summary;
          for (const panel of ['g','p']) {
            const cue = await id('spiralStatus_'+panel).textContent();
            assert(sortChords(cue).endsWith(sortChords(played)), cue+' / '+played);
          }
          await checkSpiral(model);
          assert.deepEqual(model.voices, voicesBefore, 'Spiral never mutates recorded per-beat spiral voices');
          await readSpiralCard(model, side, (slot + 2) % 3, slot % 2 ? 'Space' : 'Enter');
          if (unlockedCrest) {
            for (const panel of ['g','p']) {
              assert.equal(await id('crestStatus_'+panel).textContent(), 'Beat 1 ready. Play crest or crest voice.');
            }
            await checkCrest(crestModel);
            await readCrestCard(crestModel, side, 2, 'Enter');
            if (!checkedCrestGuest) {
              checkedCrestGuest = true;
              const guest = await page.context().newPage();
              try {
                await guest.goto(url);
                assert.equal(await guest.locator('#crestBoard_p').getAttribute('hidden'), '', 'A second same-origin page starts with Spiral Crest hidden');
                assert(await guest.locator('#crestBoard_p').isHidden(), 'Guest page cannot see active Spiral Crest session');
              } finally {
                await guest.close();
              }
            }
          } else if (crestModel) {
            await checkCrest(crestModel);
          } else {
            for (const panel of ['g','p']) assert(await id('crestBoard_'+panel).isHidden(), 'Spiral Crest waits for beat 3 of Bloom Spiral');
          }
          if (tideModel) await checkTide(tideModel);
          return result;
        }
        async function stepCrest(model, liftRole, side) {
          const slot = model.index, step = model.steps[slot], fold = 2 - step;
          const lead = model.order[fold], partner = model.order[4 - fold], center = lead === partner;
          const recVoice = model.voices[slot];
          const playedVoice = center ? 'lead' : liftRole
            ? (recVoice === 'both' ? 'lead' : 'both')
            : recVoice;
          const partnerOnly = !center && playedVoice === 'partner';
          const both = !center && playedVoice === 'both';
          const activeTones = partnerOnly ? model.recorded[partner] : model.recorded[lead];
          const expected = [...new Set([...activeTones, ...(both ? model.recorded[partner] : [])])].sort((a,b)=>a-b);
          const result = await musicInput('crest', liftRole ? 'Cycle' : 'Kept', side);
          if (expected.length) checkChord(result, expected);
          else assert.deepEqual(result, [], 'A crest rest stays silent');
          if (center && model.recorded[lead].length === 0) testedCrestRestCenter = true;
          if (center && liftRole && model.recorded[lead].length > 0) checkedCrestCenter = true;
          const unison = both && sameTones(model.names[lead], model.names[partner]);
          heardCrestUnison ||= unison;
          const voicesBefore = model.voices.slice();
          if (slot === 0 && model.history[0]) model.history = [null, null, null];
          model.history[slot] = {both, partnerOnly, action: liftRole ? 'Crest' : 'Kept', unison};
          if (slot === 0) model.passVoices = [];
          if (!model.passVoices) model.passVoices = [];
          model.passVoices.push(playedVoice);
          const unlockedTide = slot === 2 && model.passVoices.length === 3;
          if (unlockedTide) {
            tideModel = {
              order: model.order.slice(),
              steps: [model.steps[1], model.steps[0], model.steps[2]],
              voices: [model.passVoices[1], model.passVoices[0], model.passVoices[2]],
              recorded: model.recorded,
              names: model.names,
              history: [null, null, null],
              index: 0
            };
            tidePasses.push({steps: tideModel.steps.slice(), voices: tideModel.voices.slice()});
            model.passVoices = [];
          }
          model.index = (slot + 1) % 3;
          const played = expectedVoiceCard({...model, index: -1}, slot, 'crest').summary;
          for (const panel of ['g','p']) {
            const cue = await id('crestStatus_'+panel).textContent();
            assert(sortChords(cue).endsWith(sortChords(played)), cue+' / '+played);
          }
          await checkCrest(model);
          assert.deepEqual(model.voices, voicesBefore, 'Crest never mutates recorded per-beat crest voices');
          await readCrestCard(model, side, (slot + 2) % 3, slot % 2 ? 'Space' : 'Enter');
          if (unlockedTide) {
            for (const panel of ['g','p']) {
              assert.equal(await id('tideStatus_'+panel).textContent(), 'Beat 1 ready. Play tide or tide voice.');
            }
            await checkTide(tideModel);
            await readTideCard(tideModel, side, 2, 'Enter');
            if (!checkedTideGuest) {
              checkedTideGuest = true;
              const guest = await page.context().newPage();
              try {
                await guest.goto(url);
                assert.equal(await guest.locator('#tideBoard_p').getAttribute('hidden'), '', 'A second same-origin page starts with Crest Tide hidden');
                assert(await guest.locator('#tideBoard_p').isHidden(), 'Guest page cannot see active Crest Tide session');
              } finally {
                await guest.close();
              }
            }
          } else if (tideModel) {
            await checkTide(tideModel);
          } else {
            for (const panel of ['g','p']) assert(await id('tideBoard_'+panel).isHidden(), 'Crest Tide waits for beat 3 of Spiral Crest');
          }
          return result;
        }
        async function stepTide(model, shiftRole, side) {
          const slot = model.index, step = model.steps[slot], fold = 2 - step;
          const lead = model.order[fold], partner = model.order[4 - fold], center = lead === partner;
          const recVoice = model.voices[slot];
          const playedVoice = center ? 'lead' : shiftRole
            ? (recVoice === 'both' ? 'partner' : 'both')
            : recVoice;
          const partnerOnly = !center && playedVoice === 'partner';
          const both = !center && playedVoice === 'both';
          const activeTones = partnerOnly ? model.recorded[partner] : model.recorded[lead];
          const expected = [...new Set([...activeTones, ...(both ? model.recorded[partner] : [])])].sort((a,b)=>a-b);
          const controlSuffix = shiftRole ? 'Cycle' : 'Kept';
          const result = await musicInput('tide', controlSuffix, side);
          if (!touch) {
            assert.equal(await page.evaluate(() => document.activeElement.id), 'tide'+controlSuffix+'_'+side, 'Crest Tide playback button retains focus');
            checkedTideButtonFocus = true;
          }
          if (expected.length) checkChord(result, expected);
          else assert.deepEqual(result, [], 'A tide rest stays silent');
          if (center && model.recorded[lead].length === 0) testedTideRestCenter = true;
          if (center && shiftRole && model.recorded[lead].length > 0) checkedTideCenter = true;
          const unison = both && sameTones(model.names[lead], model.names[partner]);
          heardTideUnison ||= unison;
          if (slot === 0 && model.history[0]) model.history = [null, null, null];
          model.history[slot] = {both, partnerOnly, action: shiftRole ? 'Tide' : 'Kept', unison};
          model.index = (slot + 1) % 3;
          const played = expectedVoiceCard({...model, index: -1}, slot, 'tide').summary;
          for (const panel of ['g','p']) {
            const cue = await id('tideStatus_'+panel).textContent();
            assert(sortChords(cue).endsWith(sortChords(played)), cue+' / '+played);
          }
          // Immutability is proven by checkTide rendering later passes from the captured voices and by same-slot Kept playback asserts.
          await checkTide(model);
          await readTideCard(model, side, (slot + 2) % 3, slot % 2 ? 'Space' : 'Enter');
          return result;
        }
        async function stepEcho(model, backward, side) {
          const step = model.cursor;
          const fold = 2 - step;
          const lead = model.order[fold], partner = model.order[4 - fold];
          const center = lead === partner;
          const both = center ? false : model.modes[step - 1];
          const expected = [...new Set([...model.recorded[lead], ...(both ? model.recorded[partner] : [])])].sort((a,b)=>a-b);
          const result = await musicInput('echo', backward ? 'Backward' : 'Forward', side);
          if (expected.length) checkChord(result, expected);
          else assert.deepEqual(result, [], 'An echo rest stays silent');
          const unison = both && sameTones(model.names[lead], model.names[partner]);
          heardEchoUnison ||= unison;
          if (model.history[step]) model.history = [null, null, null];
          model.history[step] = {both, dir: backward ? 'Backward' : 'Forward', unison};
          model.cursor = (step + (backward ? 2 : 1)) % 3;
          const played = expectedEchoCard({...model, cursor: -1}, step).summary;
          for (const panel of ['g','p']) {
            const cue = await id('echoStatus_'+panel).textContent();
            assert(sortChords(cue).endsWith(sortChords(played)), cue+' / '+played);
          }
          await checkEcho(model);
          await readEchoCard(model, side, (step + 2) % 3, step % 2 ? 'Space' : 'Enter');
          model.walk.push(step);
          if (model.walk.length === 3) {
            // Every third Echo tap replaces Echo Cadence with the steps actually walked and restarts at beat 1.
            cadenceModel = {order: model.order.slice(), modes: model.modes.slice(), steps: model.walk.slice(),
              recorded: model.recorded, names: model.names, passModes: [], history: [null, null, null], index: 0};
            cadenceWalks.push(cadenceModel.steps.slice());
            model.walk = [];
            for (const panel of ['g','p']) {
              assert.equal(await id('cadenceStatus_'+panel).textContent(), 'Beat 1 ready. Play cadence or accent pair.');
            }
            await checkCadence(cadenceModel);
            await readCadenceCard(cadenceModel, side, 2, 'Enter');
            if (refrainModel) await checkRefrain(refrainModel);
            if (!checkedCadenceGuest) {
              checkedCadenceGuest = true;
              const guest = await page.context().newPage();
              try {
                await guest.goto(url);
                assert.equal(await guest.locator('#cadenceBoard_p').getAttribute('hidden'), '', 'A second same-origin page starts with Echo Cadence hidden');
                assert(await guest.locator('#cadenceBoard_p').isHidden(), 'Guest page cannot see active Echo Cadence session');
              } finally {
                await guest.close();
              }
            }
          } else if (cadenceModel) {
            // A partial Echo walk (1-2 taps) keeps the current cadence and its beat.
            await checkCadence(cadenceModel);
          } else {
            for (const panel of ['g','p']) assert(await id('cadenceBoard_'+panel).isHidden(), 'Echo Cadence waits for the third Echo tap');
          }
          return result;
        }
        async function takeBeat(end, side, index, expected) {
          const played = await musicInput('spool', end, side);
          if (expected.length) checkChord(played, expected);
          else assert.deepEqual(played, [], 'A stored rest stays silent');
          for (const panel of ['g', 'p']) {
            assert((await id('spoolStatus_'+panel).textContent()).includes('Beat '+(index+1)+' ·'));
            assert.equal(await id('spoolFig_'+panel).locator('li').nth(index).getAttribute('data-spent'), 'true');
          }
        }
        async function performHocket(choices, folds = [[0,'Both','p'],[1,'Solo','g'],[2,'Both','p'],[0,'Solo','g']], unfoldFlips = [false, true, false], echoDirs = [], cadenceActions = []) {
          const recorded = [];
          const recordedNames = [];
          for (let i=0;i<=4;i++) {
            const tail=i===4, side=i%2?'g':'p';
            const reply=i>0 && choices[i-1]==='Reply';
            const call=!tail && choices[i]==='Call';
            const expected=[...new Set([...(reply?originalPitches[i-1]:[]),...(call?originalPitches[i]:[])])].sort((a,b)=>a-b);
            recorded.push(expected);
            recordedNames.push(['Kite','Half Moon','Ember Peaks'].filter(name =>
              (reply ? originalNames[i-1] : []).includes(name) || (call ? originalNames[i] : []).includes(name)));
            const result=await routeHocket(tail?'Call':choices[i],side);
            if (expected.length) checkChord(result,expected);
            else assert.deepEqual(result,[],'A quiet beat has no replacement sound');
            const cue=await id('hocketStatus_'+side).textContent();
            assert(cue.includes('Beat '+(i+1)+'/5'));
            assert(cue.includes('Call '+(call?printed[i]:'–')+' · Reply '+(reply?printed[i-1]:'–')));
            for (const panel of ['g','p']) {
              const fig=id('hocketFig_'+panel);
              assert.equal(await fig.getByRole('table',{includeHidden:true}).count(),1);
              assert.equal(await fig.locator('th[aria-current=step]').textContent(),tail?'5 · End':String(i+1));
              assert.equal(await id('hocketReply_'+panel).isDisabled(),i===3);
              if (!tail && !call) {
                const queued=fig.locator('tr[data-lane=Reply] td[data-phase=queued]');
                assert.equal(await queued.getAttribute('data-pulse'),String(printed[i]));
                assert((await queued.textContent()).includes('Queued'));
                const label = await queued.getAttribute('aria-label');
                if (panel===side && label.includes(', Rest,')) assert((await queued.innerText()).includes('Rest'));
              }
            }
            if (i === 0 && previousSpool) {
              await takeBeat('Last','p',4,previousSpool[4]);
              assert.equal(await id('scodaFig_p').locator('.scoda-card[aria-current=step]').getAttribute('data-fold'),String(codaModel.next));
              await checkCoda(codaModel);
              await readCard(codaModel, 'p', 0, 'Enter');
              if (unfoldModel) {
                await checkUnfold(unfoldModel);
                await readUnfoldCard(unfoldModel, 'p', 1, 'Enter');
              }
              if (echoModel) {
                await checkEcho(echoModel);
                await readEchoCard(echoModel, 'p', 2, 'Enter');
              }
              if (cadenceModel) {
                // Hocket beat 1 and a refill pick keep Echo Cadence.
                await checkCadence(cadenceModel);
                await readCadenceCard(cadenceModel, 'p', 1, 'Enter');
              }
              if (refrainModel) {
                await checkRefrain(refrainModel);
                await readRefrainCard(refrainModel, 'p', 1, 'Enter');
              }
              if (pivotModel) {
                await checkPivot(pivotModel);
                await readPivotCard(pivotModel, 'p', 1, 'Enter');
              }
              if (mirrorModel) {
                await checkMirror(mirrorModel);
                await readMirrorCard(mirrorModel, 'p', 1, 'Enter');
              }
              if (bloomModel) {
                await checkBloom(bloomModel);
                await readBloomCard(bloomModel, 'p', 1, 'Enter');
              }
              if (spiralModel) {
                await checkSpiral(spiralModel);
                await readSpiralCard(spiralModel, 'p', 1, 'Enter');
              }
              if (crestModel) {
                await checkCrest(crestModel);
                await readCrestCard(crestModel, 'p', 1, 'Enter');
              }
              if (tideModel) {
                await checkTide(tideModel);
                await readTideCard(tideModel, 'p', 1, 'Enter');
              }
            }
            if (i === 3 && !previousSpool) assert(await id('spoolBoard_p').isHidden());
            if (i===3) assert.equal(await page.evaluate(()=>document.activeElement.id),'hocketCall_'+side);
            if (i === 3 && unfoldModel) {
              // All 4 pending beats have now been routed: Unfold must remain active and playable before beat 5 completes.
              await stepUnfold(unfoldModel, false, 'p');
            }
            if (i === 3 && echoModel) {
              // All 4 pending beats have now been routed: Unfold Echo must also remain active and playable before beat 5 completes.
              await stepEcho(echoModel, true, 'p');
            }
            if (i === 3 && cadenceModel) {
              // With 4 Hocket beats pending, Echo Cadence still plays its retained walk.
              await stepCadence(cadenceModel, true, 'g');
            }
            if (i === 3 && refrainModel) {
              // With 4 Hocket beats pending, Cadence Refrain still plays its retained return.
              await stepRefrain(refrainModel, false, 'p');
            }
            if (i === 3 && pivotModel) {
              // With 4 Hocket beats pending, Refrain Pivot still plays its retained pass.
              await stepPivot(pivotModel, false, 'g');
            }
            if (i === 3 && mirrorModel) {
              // With 4 Hocket beats pending, Pivot Mirror still plays its retained pass.
              await stepMirror(mirrorModel, false, 'p');
            }
            if (i === 3 && bloomModel) {
              // With 4 Hocket beats pending, Mirror Bloom still plays its retained pass.
              await stepBloom(bloomModel, false, 'g');
            }
            if (i === 3 && spiralModel) {
              // With 4 Hocket beats pending, Bloom Spiral still plays its retained pass.
              await stepSpiral(spiralModel, false, 'p');
            }
            if (i === 3 && crestModel) {
              // With 4 Hocket beats pending, Spiral Crest still plays its retained pass.
              await stepCrest(crestModel, false, 'g');
            }
            if (i === 3 && tideModel) {
              // With 4 Hocket beats pending, Crest Tide still plays its retained pass.
              await stepTide(tideModel, false, 'p');
            }
            if (tail) assert(cue.includes('Phrase complete.'));
          }
          for (const panel of ['g','p']) {
            assert.equal(await id('scodaBoard_'+panel).getAttribute('hidden'), '', 'A new complete Hocket clears the old coda on '+panel);
            assert.equal(await id('unfoldBoard_'+panel).getAttribute('hidden'), '', 'A new complete Hocket clears Coda Unfold on '+panel);
            assert.equal(await id('echoBoard_'+panel).getAttribute('hidden'), '', 'A new complete Hocket clears Unfold Echo on '+panel);
            assert.equal(await id('cadenceBoard_'+panel).getAttribute('hidden'), '', 'A new complete Hocket clears Echo Cadence on '+panel);
            assert(await id('cadenceBoard_'+panel).isHidden(), 'Beat 5 hides Echo Cadence on '+panel);
            assert.equal(await id('refrainBoard_'+panel).getAttribute('hidden'), '', 'A new complete Hocket clears Cadence Refrain on '+panel);
            assert(await id('refrainBoard_'+panel).isHidden(), 'Beat 5 hides Cadence Refrain on '+panel);
            assert.equal(await id('pivotBoard_'+panel).getAttribute('hidden'), '', 'A new complete Hocket clears Refrain Pivot on '+panel);
            assert(await id('pivotBoard_'+panel).isHidden(), 'Beat 5 hides Refrain Pivot on '+panel);
            assert.equal(await id('mirrorBoard_'+panel).getAttribute('hidden'), '', 'A new complete Hocket clears Pivot Mirror on '+panel);
            assert(await id('mirrorBoard_'+panel).isHidden(), 'Beat 5 hides Pivot Mirror on '+panel);
            assert.equal(await id('bloomBoard_'+panel).getAttribute('hidden'), '', 'A new complete Hocket clears Mirror Bloom on '+panel);
            assert(await id('bloomBoard_'+panel).isHidden(), 'Beat 5 hides Mirror Bloom on '+panel);
            assert.equal(await id('spiralBoard_'+panel).getAttribute('hidden'), '', 'A new complete Hocket clears Bloom Spiral on '+panel);
            assert(await id('spiralBoard_'+panel).isHidden(), 'Beat 5 hides Bloom Spiral on '+panel);
            assert.equal(await id('crestBoard_'+panel).getAttribute('hidden'), '', 'A new complete Hocket clears Spiral Crest on '+panel);
            assert(await id('crestBoard_'+panel).isHidden(), 'Beat 5 hides Spiral Crest on '+panel);
            assert.equal(await id('tideBoard_'+panel).getAttribute('hidden'), '', 'A new complete Hocket clears Crest Tide on '+panel);
            assert(await id('tideBoard_'+panel).isHidden(), 'Beat 5 hides Crest Tide on '+panel);
          }
          assert(await id('scodaBoard_p').isHidden(),'A new complete Hocket clears the old coda');
          assert(await id('unfoldBoard_p').isHidden(),'A new complete Hocket clears Coda Unfold');
          assert(await id('echoBoard_p').isHidden(),'A new complete Hocket clears Unfold Echo');
          unfoldModel = null;
          echoModel = null;
          cadenceModel = null;
          refrainModel = null;
          pivotModel = null;
          mirrorModel = null;
          bloomModel = null;
          spiralModel = null;
          crestModel = null;
          tideModel = null;
          const spool = id('spoolFig_p');
          assert.equal(await spool.locator('li[data-spent=true]').count(), 0);
          for (const [i,end] of [[0,'First'],[4,'Last'],[3,'Last'],[1,'First']]) {
            await takeBeat(end, i%2 ? 'g' : 'p', i, recorded[i]);
          }
          assert.equal(await spool.locator('li[data-spent=false] small').textContent(), 'Either end');
          assert(await id('scodaBoard_p').isHidden(),'Four picks leave the coda locked');
          await takeBeat(previousSpool ? 'First' : 'Last', 'p', 2, recorded[2]);
          assert.match(await id('spoolStatus_p').textContent(), /Spool complete/);
          const order = [0,4,3,1,2];
          const model = {order, recorded, names: recordedNames, history: [null,null,null], next: 0};
          await checkCoda(model);
          await readCard(model, 'p', 2, 'Enter');
          for (const [fold, mode, side] of folds) {
            const lead = order[fold], partner = order[4-fold];
            const both = mode === 'Both' && lead !== partner;
            const expected = [...new Set([...recorded[lead], ...(both ? recorded[partner] : [])])].sort((a,b)=>a-b);
            const result = await musicInput('scoda', mode, side);
            if (expected.length) checkChord(result,expected);
            else assert.deepEqual(result,[], 'The folded rest stays silent');
            const unison = both && sameTones(recordedNames[lead], recordedNames[partner]);
            heardUnison ||= unison;
            if (fold === 0 && model.history[0]) model.history = [null,null,null];
            model.history[fold] = {both, unison};
            model.next = (fold + 1) % 3;
            const played = expectedCard({...model, next: -1}, fold).summary;
            for (const panel of ['g','p']) {
              const cue = await id('scodaStatus_'+panel).textContent();
              assert(sortChords(cue).endsWith(sortChords(played)), cue+' / '+played);
            }
            await checkCoda(model);
            await readCard(model, side, (fold + 2) % 3, fold % 2 ? 'Space' : 'Enter');
            if (fold < 2) {
              if (unfoldModel) await checkUnfold(unfoldModel);
              else assert(await id('unfoldBoard_'+side).isHidden(), 'Coda Unfold unlocks only after the 3rd fold');
            } else {
              unfoldModel = {
                order: order.slice(),
                modes: [model.history[0].both, model.history[1].both],
                recorded,
                names: recordedNames,
                history: [null, null, null],
                step: 0
              };
              for (const panel of ['g','p']) {
                assert.equal(await id('unfoldStatus_'+panel).textContent(), 'Center ready. Unfold kept or flipped.');
              }
              await checkUnfold(unfoldModel);
              await readUnfoldCard(unfoldModel, side, 2, 'Enter');
              if (!checkedUnfoldGuest) {
                checkedUnfoldGuest = true;
                const guest = await page.context().newPage();
                try {
                  await guest.goto(url);
                  assert.equal(await guest.locator('#unfoldBoard_p').getAttribute('hidden'), '', 'A second same-origin page starts with Coda Unfold hidden');
                  assert(await guest.locator('#unfoldBoard_p').isHidden(), 'Guest page cannot see active Coda Unfold session');
                } finally {
                  await guest.close();
                }
              }
            }
          }
          for (const [idx, flipped] of unfoldFlips.entries()) {
            const playedStep = unfoldModel.step;
            await stepUnfold(unfoldModel, flipped, idx % 2 ? 'g' : 'p');
            if (playedStep < 2) {
              if (echoModel) await checkEcho(echoModel);
              else assert(await id('echoBoard_'+(idx % 2 ? 'g' : 'p')).isHidden(), 'Unfold Echo unlocks only after the 3rd Unfold step');
            } else {
              echoModel = {
                order: unfoldModel.order.slice(),
                modes: [unfoldModel.history[1].both, unfoldModel.history[2].both],
                recorded: unfoldModel.recorded,
                names: unfoldModel.names,
                history: [null, null, null],
                cursor: 0,
                walk: []
              };
              for (const panel of ['g','p']) {
                assert.equal(await id('echoStatus_'+panel).textContent(), 'Center ready. Echo forward or backward.');
              }
              await checkEcho(echoModel);
              await readEchoCard(echoModel, idx % 2 ? 'g' : 'p', 2, 'Enter');
              if (!checkedEchoGuest) {
                checkedEchoGuest = true;
                const guest = await page.context().newPage();
                try {
                  await guest.goto(url);
                  assert.equal(await guest.locator('#echoBoard_p').getAttribute('hidden'), '', 'A second same-origin page starts with Unfold Echo hidden');
                  assert(await guest.locator('#echoBoard_p').isHidden(), 'Guest page cannot see active Unfold Echo session');
                } finally {
                  await guest.close();
                }
              }
            }
          }
          for (const [idx, backward] of echoDirs.entries()) {
            await stepEcho(echoModel, backward, idx % 2 ? 'g' : 'p');
          }
          for (const [idx, accent] of cadenceActions.entries()) {
            await stepCadence(cadenceModel, accent, idx % 2 ? 'g' : 'p');
          }
          codaModel = model;
          previousSpool = recorded;
        }
        await performHocket(['Reply','Call','Call','Reply'], [[0,'Both','p'],[1,'Solo','g'],[2,'Both','p'],[0,'Solo','g']], [false, true], []);
        // Unlock Unfold Echo by finishing step 2 (Outer), then test bidirectional wrap, partial retention, replacement, and rest center.
        await stepUnfold(unfoldModel, false, 'p');
        echoModel = {
          order: unfoldModel.order.slice(),
          modes: [unfoldModel.history[1].both, unfoldModel.history[2].both],
          recorded: unfoldModel.recorded,
          names: unfoldModel.names,
          history: [null, null, null],
          cursor: 0,
          walk: []
        };
        for (const panel of ['g','p']) {
          assert.equal(await id('echoStatus_'+panel).textContent(), 'Center ready. Echo forward or backward.');
        }
        await checkEcho(echoModel);
        await readEchoCard(echoModel, 'p', 1, 'Enter');
        if (!checkedEchoGuest) {
          checkedEchoGuest = true;
          const guest = await page.context().newPage();
          try {
            await guest.goto(url);
            assert.equal(await guest.locator('#echoBoard_p').getAttribute('hidden'), '', 'A second same-origin page starts with Unfold Echo hidden');
            assert(await guest.locator('#echoBoard_p').isHidden(), 'Guest page cannot see active Unfold Echo session');
          } finally {
            await guest.close();
          }
        }
        // Forward, Backward, Backward walks Center -> Inner -> Center, so the first Echo Cadence records the non-linear steps [0, 1, 0].
        for (const [backward, side] of [[false,'g'],[true,'p'],[true,'g']]) {
          await stepEcho(echoModel, backward, side);
        }
        assert.deepEqual(cadenceModel.steps, [0,1,0], 'Echo Cadence records the actual non-linear walk');
        assert.equal(await id('cadenceFig_p').locator('.scoda-card').nth(2).locator('.scoda-title').textContent(), '3. CENTER', 'A repeated step gets its own beat card');
        // Kept, Accent, Accent (on Center, which still plays once), then Kept again wraps to beat 1 and clears the old history.
        // Beat 3 unlocked Cadence Refrain in reverse order [0, 1, 0] with per-beat modes [false, true, false].
        for (const [accent, side] of [[false,'p'],[true,'g'],[true,'p']]) await stepCadence(cadenceModel, accent, side);
        assert.deepEqual(refrainModel.steps, [0,1,0], 'Cadence Refrain reverses the completed cadence pass');
        assert.deepEqual(refrainModel.modes, [false,true,false], 'Cadence Refrain captures exact per-beat modes');
        for (const [hushed, side] of [[true,'g'],[true,'p'],[false,'g'],[false,'p']]) await stepRefrain(refrainModel, hushed, side);
        // Completing beat 3 of Refrain unlocked Refrain Pivot with [false, false, false] on [0, 1, 0]; 4 Refrain taps leave refrain.index = 1 and passModes = [false].
        assert.deepEqual(pivotModel.steps, [0,1,0], 'Refrain Pivot captures the Refrain steps');
        assert.deepEqual(pivotModel.modes, [false,false,false], 'Refrain Pivot captures the hushed and solo Refrain passModes');
        // Play 3 Pivot beats (including Pivot on Center beat 1), leaving focus check on slot 2.
        for (const [pivoted, side] of [[true,'g'],[true,'p'],[false,'g']]) await stepPivot(pivotModel, pivoted, side);
        await tap(page.getByRole('tab',{name:'Postcard Pairs',exact:true}));
        await page.evaluate(() => {
          const card = document.querySelector('#pivotFig_p .scoda-card[data-slot="2"]');
          card.focus();
          window.__focusedPivotCard = card;
          window.__pivotStatusMutations = 0;
          for (const id of ['pivotStatus_g', 'pivotStatus_p']) {
            new MutationObserver(() => { window.__pivotStatusMutations++; })
              .observe(document.getElementById(id), {childList: true, characterData: true, subtree: true});
          }
        });
        assert(await page.evaluate(() => document.activeElement === window.__focusedPivotCard), 'Beat 3 pivot card is focused before partial Refrain tap');
        // Play beat 2 of Refrain (Hushed, partial pass), verifying Pivot DOM/focus and status stay untouched.
        await page.evaluate(() => { document.getElementById('refrainHush_p').click(); });
        await tones();
        refrainModel.history[1] = {both: false, action: 'Hushed', unison: false};
        refrainModel.passModes.push(false);
        refrainModel.index = 2;
        assert.deepEqual(await page.evaluate(() => ({
          sameFocus: document.activeElement === window.__focusedPivotCard,
          connected: window.__focusedPivotCard.isConnected,
          sameNode: document.querySelector('#pivotFig_p .scoda-card[data-slot="2"]') === window.__focusedPivotCard,
          mutations: window.__pivotStatusMutations
        })), {sameFocus: true, connected: true, sameNode: true, mutations: 0}, 'Partial Refrain tap leaves focused Pivot card and status regions untouched');
        checkedPivotFocusPreserve = true;
        await checkRefrain(refrainModel);
        await checkPivot(pivotModel);
        // Focus beat 3 of Pivot Mirror and play a partial Pivot beat without touching Mirror DOM/focus or status regions.
        await tap(page.getByRole('tab',{name:'Postcard Pairs',exact:true}));
        await page.evaluate(() => {
          const card = document.querySelector('#mirrorFig_p .scoda-card[data-slot="2"]');
          card.focus();
          window.__focusedMirrorCard = card;
          window.__mirrorStatusMutations = 0;
          for (const id of ['mirrorStatus_g', 'mirrorStatus_p']) {
            new MutationObserver(() => { window.__mirrorStatusMutations++; })
              .observe(document.getElementById(id), {childList: true, characterData: true, subtree: true});
          }
        });
        assert(await page.evaluate(() => document.activeElement === window.__focusedMirrorCard), 'Beat 3 mirror card is focused before partial Pivot tap');
        await page.evaluate(() => { document.getElementById('pivotKept_p').click(); });
        await tones();
        pivotModel.history = [{both: false, partnerOnly: false, action: 'Kept', unison: false}, null, null];
        pivotModel.passVoices = ['lead'];
        pivotModel.index = 1;
        assert.deepEqual(await page.evaluate(() => ({
          sameFocus: document.activeElement === window.__focusedMirrorCard,
          connected: window.__focusedMirrorCard.isConnected,
          sameNode: document.querySelector('#mirrorFig_p .scoda-card[data-slot="2"]') === window.__focusedMirrorCard,
          mutations: window.__mirrorStatusMutations
        })), {sameFocus: true, connected: true, sameNode: true, mutations: 0}, 'Partial Pivot tap leaves focused Mirror card and status regions untouched');
        checkedMirrorFocusPreserve = true;
        await checkPivot(pivotModel);
        await checkMirror(mirrorModel);
        // Play Refrain beat 3 (Kept -> passModes [false, false, false] -> stays Pivot), then continue into Cadence focus check.
        // Note: first leave Pivot on beat 3 before mid-pass tests.
        // Focus beat 3 of Cadence Refrain, perform partial Cadence beat 1 (Kept) without pointer-focusing the Cadence button,
        // and assert the exact focused Refrain card stays activeElement with zero status mutations.
        await tap(page.getByRole('tab',{name:'Postcard Pairs',exact:true}));
        await page.evaluate(() => {
          const card = document.querySelector('#refrainFig_p .scoda-card[data-slot="2"]');
          card.focus();
          window.__focusedRefrainCard = card;
          window.__refrainStatusMutations = 0;
          for (const id of ['refrainStatus_g', 'refrainStatus_p']) {
            new MutationObserver(() => { window.__refrainStatusMutations++; })
              .observe(document.getElementById(id), {childList: true, characterData: true, subtree: true});
          }
        });
        assert(await page.evaluate(() => document.activeElement === window.__focusedRefrainCard), 'Beat 3 refrain card is focused before partial Cadence tap');
        await page.evaluate(() => { document.getElementById('cadenceKept_p').click(); });
        await tones();
        cadenceModel.history = [{both: false, action: 'Kept', unison: false}, null, null];
        cadenceModel.passModes = [false];
        cadenceModel.index = 1;
        assert.deepEqual(await page.evaluate(() => ({
          sameFocus: document.activeElement === window.__focusedRefrainCard,
          connected: window.__focusedRefrainCard.isConnected,
          sameNode: document.querySelector('#refrainFig_p .scoda-card[data-slot="2"]') === window.__focusedRefrainCard,
          mutations: window.__refrainStatusMutations
        })), {sameFocus: true, connected: true, sameNode: true, mutations: 0}, 'Partial Cadence tap leaves focused Refrain card and status regions untouched');
        checkedRefrainFocusPreserve = true;
        await checkCadence(cadenceModel);
        await checkRefrain(refrainModel);
        // Focus beat 3 of [0, 1, 0], perform a partial Echo tap, and verify the exact focused DOM card stays activeElement and status regions do not rewrite.
        await tap(page.getByRole('tab',{name:'Postcard Pairs',exact:true}));
        await page.evaluate(() => {
          const card = document.querySelector('#cadenceFig_p .scoda-card[data-beat="2"]');
          card.focus();
          window.__focusedCadenceCard = card;
          window.__cadenceStatusMutations = 0;
          for (const id of ['cadenceStatus_g', 'cadenceStatus_p']) {
            new MutationObserver(() => { window.__cadenceStatusMutations++; })
              .observe(document.getElementById(id), {childList: true, characterData: true, subtree: true});
          }
        });
        assert(await page.evaluate(() => document.activeElement === window.__focusedCadenceCard), 'Beat 3 cadence card is focused before partial Echo tap');
        // Programmatic click triggers playUnfoldEcho without Playwright pointer-focusing the Echo button, preserving card focus across renderEchoCadence.
        await page.evaluate(() => { document.getElementById('echoBackward_p').click(); });
        const echoRes = await tones();
        const echoStep0 = echoModel.cursor;
        const echoFold0 = 2 - echoStep0;
        const echoLead0 = echoModel.order[echoFold0], echoPartner0 = echoModel.order[4 - echoFold0];
        const echoBoth0 = echoLead0 === echoPartner0 ? false : echoModel.modes[echoStep0 - 1];
        const echoExp0 = [...new Set([...echoModel.recorded[echoLead0], ...(echoBoth0 ? echoModel.recorded[echoPartner0] : [])])].sort((a,b)=>a-b);
        if (echoExp0.length) checkChord(echoRes, echoExp0);
        else assert.deepEqual(echoRes, []);
        if (echoModel.history[echoStep0]) echoModel.history = [null, null, null];
        echoModel.history[echoStep0] = {both: echoBoth0, dir: 'Backward', unison: echoBoth0 && sameTones(echoModel.names[echoLead0], echoModel.names[echoPartner0])};
        echoModel.cursor = (echoStep0 + 2) % 3;
        echoModel.walk.push(echoStep0);
        assert.deepEqual(await page.evaluate(() => ({
          sameFocus: document.activeElement === window.__focusedCadenceCard,
          connected: window.__focusedCadenceCard.isConnected,
          sameNode: document.querySelector('#cadenceFig_p .scoda-card[data-beat="2"]') === window.__focusedCadenceCard,
          mutations: window.__cadenceStatusMutations
        })), {sameFocus: true, connected: true, sameNode: true, mutations: 0}, 'Partial Echo tap leaves focused Cadence card and status regions untouched');
        await checkEcho(echoModel);
        await checkCadence(cadenceModel);
        // Exercise partial 5-pick refill + 2-fold + 3rd-fold replacement of Unfold (while Echo stays retained!), then 3rd-step replacement of Echo with a silent Rest center.
        for (const [n, [i,end]] of [[4,'Last'],[3,'Last'],[0,'First'],[2,'Last'],[1,'First']].entries()) {
          await takeBeat(end, i%2 ? 'g' : 'p', i, previousSpool[i]);
          await checkUnfold(unfoldModel);
          await checkEcho(echoModel);
          await checkCadence(cadenceModel);
          if (n === 1) {
            // Finishing a 3-tap walk after two refill picks snapshots the intact Echo order and modes, not the half-refilled spool.
            await stepEcho(echoModel, false, 'g');
            await stepEcho(echoModel, true, 'p');
            assert.deepEqual(cadenceModel.steps, [2,1,2], 'A mid-refill walk replaces Echo Cadence');
            assert.deepEqual(cadenceModel.order, echoModel.order, 'Mid-refill cadence copies the Echo order');
            assert.deepEqual(cadenceModel.modes, echoModel.modes, 'Mid-refill cadence copies the Echo modes');
          }
        }
        codaModel = {order: [4,3,0,2,1], recorded: previousSpool, names: unfoldModel.names, history: [null, null, null], next: 0};
        for (const [fold, mode, side] of [[0,'Solo','p'],[1,'Both','g']]) {
          await musicInput('scoda', mode, side);
          const both = mode === 'Both';
          const lead = codaModel.order[fold], partner = codaModel.order[4-fold];
          codaModel.history[fold] = {both, unison: both && sameTones(codaModel.names[lead], codaModel.names[partner])};
          codaModel.next = (fold + 1) % 3;
          await checkUnfold(unfoldModel);
          await checkEcho(echoModel);
          await checkCadence(cadenceModel);
        }
        await musicInput('scoda', 'Both', 'p');
        codaModel.history[2] = {both: false, unison: false};
        codaModel.next = 0;
        unfoldModel = {
          order: [4,3,0,2,1],
          modes: [false, true],
          recorded: previousSpool,
          names: unfoldModel.names,
          history: [null, null, null],
          step: 0
        };
        assert.equal(await id('unfoldStatus_g').textContent(), 'Center ready. Unfold kept or flipped.');
        await checkUnfold(unfoldModel);
        // Echo from the previous Unfold must still be retained at cursor 1 after Spool Coda replaced Unfold, and play the old retained Echo order/pitches!
        await checkEcho(echoModel);
        assert.notDeepEqual(echoModel.order, unfoldModel.order, 'Retained Echo order differs from newly installed Unfold order');
        await checkCadence(cadenceModel);
        await stepEcho(echoModel, false, 'p');
        // A second tap leaves exactly two steps in the walk before the Echo snapshot is replaced.
        await stepEcho(echoModel, true, 'g');
        assert.equal(echoModel.walk.length, 2, 'Two Echo taps are pending when Unfold replaces Echo');
        assert.deepEqual(unfoldModel.recorded[unfoldModel.order[2]], [], 'Center pick for rest test must have empty recorded pitches');
        const restCenterNotes = await stepUnfold(unfoldModel, true, 'g');
        assert.deepEqual(restCenterNotes, [], 'Rest center emits zero tones');
        const restCenterLabel = await id('unfoldFig_g').locator('.scoda-card[data-step="0"] .scoda-node b').textContent();
        assert.equal(restCenterLabel, (unfoldModel.order[2] + 1) + ':Rest', 'Rest center renders Pick:Rest label');
        testedUnfoldRestCenter = unfoldModel.recorded[unfoldModel.order[2]].length === 0
          && restCenterNotes.length === 0
          && restCenterLabel === (unfoldModel.order[2] + 1) + ':Rest';
        // Partial Unfold steps 0 and 1 retain the previous Echo! Flip step 1 (Inner -> Solo) and keep step 2 (Outer -> Solo)
        // so the replacement Echo has [false, false], contrasting with the retained Cadence's [true, true].
        await checkEcho(echoModel);
        await checkCadence(cadenceModel);
        await stepUnfold(unfoldModel, true, 'p');
        await checkEcho(echoModel);
        await checkCadence(cadenceModel);
        // Step 2 finishes the new 3-step Unfold pass and replaces Echo (resetting cursor = 0, modes = [false, false], Rest center).
        await stepUnfold(unfoldModel, false, 'g');
        echoModel = {
          order: unfoldModel.order.slice(),
          modes: [unfoldModel.history[1].both, unfoldModel.history[2].both],
          recorded: unfoldModel.recorded,
          names: unfoldModel.names,
          history: [null, null, null],
          cursor: 0,
          walk: []
        };
        assert.deepEqual(echoModel.modes, [false, false], 'Replacement Echo records contrasting Solo modes');
        assert.equal(await id('echoStatus_g').textContent(), 'Center ready. Echo forward or backward.');
        await checkEcho(echoModel);
        // Replacing Unfold Echo resets its walk but keeps Echo Cadence, which still plays the old walk, order, and [true, true] modes.
        assert.notDeepEqual(cadenceModel.order, echoModel.order, 'Retained cadence order differs from the replacement Echo order');
        assert.notDeepEqual(cadenceModel.modes, echoModel.modes, 'Retained cadence modes contrast with replacement Echo modes');
        await checkCadence(cadenceModel);
        await stepCadence(cadenceModel, false, 'g');
        await stepCadence(cadenceModel, false, 'p');
        const cadenceBeforeReplacement = cadenceModel;
        assert.deepEqual(echoModel.recorded[echoModel.order[2]], [], 'Echo center pick for rest test must have empty recorded pitches');
        const restEchoNotes = await stepEcho(echoModel, true, 'p');
        // One tap after the replacement must not combine with the two pending taps from the old Echo.
        assert.equal(cadenceModel, cadenceBeforeReplacement, 'One Echo tap after replacement keeps the old cadence');
        assert.deepEqual(cadenceModel.steps, [2,1,2]);
        assert.deepEqual(restEchoNotes, [], 'Echo rest center emits zero tones');
        const restEchoLabel = await id('echoFig_p').locator('.scoda-card[data-step="0"] .scoda-node b').textContent();
        assert.equal(restEchoLabel, (echoModel.order[2] + 1) + ':Rest', 'Echo rest center renders Pick:Rest label');
        testedEchoRestCenter = echoModel.recorded[echoModel.order[2]].length === 0
          && restEchoNotes.length === 0
          && restEchoLabel === (echoModel.order[2] + 1) + ':Rest';
        await stepEcho(echoModel, false, 'g');
        await stepEcho(echoModel, false, 'p');
        // That third tap (Center -> Outer -> Center) replaced Echo Cadence with a contrasting walk, a new order, and a silent Rest center.
        assert.deepEqual(cadenceModel.steps, [0,2,0], 'A new three-tap walk replaces Echo Cadence');
        assert.equal(cadenceModel.index, 0, 'Replacement restarts at beat 1');
        assert.deepEqual(cadenceWalks, [[0,1,0],[2,1,2],[0,2,0]], 'Each completed walk replaced the cadence in order');
        assert.deepEqual(cadenceModel.recorded[cadenceModel.order[2]], [], 'Cadence center pick for rest test must have empty recorded pitches');
        const refrainBeforeMidPass = refrainModel;
        const restCadenceNotes = await stepCadence(cadenceModel, false, 'g');
        // Two prior beats played on [2,1,2] before Echo replaced Cadence; 1 beat on [0,2,0] must not leak to replace Refrain.
        assert.equal(refrainModel, refrainBeforeMidPass, 'One Cadence beat after Cadence replacement keeps the old refrain');
        checkedRefrainMidPassNonLeak = true;
        assert.deepEqual(restCadenceNotes, [], 'Cadence rest center emits zero tones');
        const restCadenceLabel = await id('cadenceFig_g').locator('.scoda-card[data-beat="0"] .scoda-node b').textContent();
        assert.equal(restCadenceLabel, (cadenceModel.order[2] + 1) + ':Rest', 'Cadence rest center renders Pick:Rest label');
        testedCadenceRestCenter = cadenceModel.recorded[cadenceModel.order[2]].length === 0
          && restCadenceNotes.length === 0
          && restCadenceLabel === (cadenceModel.order[2] + 1) + ':Rest';
        await stepCadence(cadenceModel, true, 'p');
        await stepCadence(cadenceModel, false, 'g');
        // Beat 3 replaced Refrain with reversed [0,2,0] and modes [false, true, false], with a silent Rest center at slot 0.
        assert.notEqual(refrainModel, refrainBeforeMidPass, 'Completing beat 3 of the replacement Cadence replaces Cadence Refrain');
        assert.deepEqual(refrainModel.steps, [0,2,0], 'Replacement refrain reverses the new cadence steps');
        assert.deepEqual(refrainModel.modes, [false,true,false], 'Replacement refrain captures the accented Outer mode');
        assert.equal(refrainModel.index, 0, 'Replacement refrain starts at beat 1');
        const restRefrainNotes = await stepRefrain(refrainModel, false, 'g');
        assert.deepEqual(restRefrainNotes, [], 'Refrain rest center emits zero tones');
        const restRefrainLabel = await id('refrainFig_g').locator('.scoda-card[data-slot="0"] .scoda-node b').textContent();
        assert.equal(restRefrainLabel, (refrainModel.order[2] + 1) + ':Rest', 'Refrain rest center renders Pick:Rest label');
        testedRefrainRestCenter = refrainModel.recorded[refrainModel.order[2]].length === 0
          && restRefrainNotes.length === 0
          && restRefrainLabel === (refrainModel.order[2] + 1) + ':Rest';
        await stepRefrain(refrainModel, true, 'p');
        // Before beat 3 of replacement Refrain, complete the Echo/Cadence sequence? Wait: stepRefrain slot 1 left refrainModel.passModes with 2 beats [false, false].
        const pivotBeforeRefrainFinish = pivotModel;
        await stepRefrain(refrainModel, false, 'g');
        // Beat 3 replaced Refrain Pivot with [0,2,0] and Rest center; also test Pivot when partner is Rest!
        assert.notEqual(pivotModel, pivotBeforeRefrainFinish, 'Completing beat 3 of Refrain replaces Refrain Pivot');
        assert.deepEqual(pivotModel.steps, [0,2,0]);
        assert.deepEqual(pivotModel.modes, [false,false,false]);
        const restPivotNotes = await stepPivot(pivotModel, false, 'g');
        assert.deepEqual(restPivotNotes, [], 'Pivot rest center emits zero tones');
        const restPivotLabel = await id('pivotFig_g').locator('.scoda-card[data-slot="0"] .scoda-node b').textContent();
        assert.equal(restPivotLabel, (pivotModel.order[2] + 1) + ':Rest', 'Pivot rest center renders Pick:Rest label');
        testedPivotRestCenter ||= pivotModel.recorded[pivotModel.order[2]].length === 0
          && restPivotNotes.length === 0
          && restPivotLabel === (pivotModel.order[2] + 1) + ':Rest';
        const pivotPartnerIdx = pivotModel.order[4];
        const pivotLeadIdx = pivotModel.order[0];
        if (pivotModel.recorded[pivotPartnerIdx].length === 0 && pivotModel.recorded[pivotLeadIdx].length > 0) {
          const silentPivot = await stepPivot(pivotModel, true, 'p');
          assert.deepEqual(silentPivot, [], 'Pivoting onto a resting partner emits zero tones');
        } else {
          await stepPivot(pivotModel, false, 'p');
        }
        await stepUnfold(unfoldModel, false, 'p');
        await checkEcho(echoModel);
        await checkCadence(cadenceModel);
        await checkRefrain(refrainModel);
        await checkPivot(pivotModel);
        // Accent the Solo Inner pair (two rests: silent but BOTH 2×), keep the Solo Outer pair (no partner leak), wrap to beat 1
        // (stale Accent cleared from the upcoming card), then keep and accent again so the same Outer pair is heard both ways.
        await performHocket(['Call','Reply','Call','Call'], [[0,'Both','p'],[1,'Solo','g'],[2,'Both','p'],[0,'Solo','g']], [true, false, true], [false, false, true, true],
          [false, true, false, false, false, true]);
        // Slot 0 of the resulting Refrain is the Accented Outer pair with a partner-only pitch: hush drops it, next Kept restores it.
        await stepRefrain(refrainModel, true, 'g');
        await stepRefrain(refrainModel, false, 'p');
        await stepRefrain(refrainModel, false, 'g');
        await stepRefrain(refrainModel, false, 'p');
        // Finish the pending Echo walk so cursor lands on Outer (2), then walk [Outer, Center, Outer] and play Outer Solo -> Center -> Outer Accent Together.
        await stepEcho(echoModel, false, 'g');
        await stepEcho(echoModel, false, 'p');
        assert.equal(echoModel.cursor, 2, 'Echo cursor starts on Outer for repeated-pair mixed-mode Refrain');
        await stepEcho(echoModel, false, 'g');
        await stepEcho(echoModel, true, 'p');
        await stepEcho(echoModel, false, 'g');
        assert.deepEqual(cadenceModel.steps, [2, 0, 2], 'Echo walk records Outer -> Center -> Outer');
        await stepCadence(cadenceModel, false, 'g');
        await stepCadence(cadenceModel, false, 'p');
        await stepCadence(cadenceModel, true, 'g');
        assert.deepEqual(refrainModel.steps, [2, 0, 2], 'Refrain reverses Outer -> Center -> Outer');
        assert.deepEqual(refrainModel.modes, [true, false, false], 'Refrain captures distinct per-beat modes on the repeated Outer pair');
        for (const panel of ['g','p']) {
          assert.equal(await id('refrainFig_'+panel).locator('.scoda-card[data-slot="0"] .scoda-badge').textContent(), 'BOTH 2×');
          assert.equal(await id('refrainFig_'+panel).locator('.scoda-card[data-slot="1"] .scoda-badge').textContent(), 'CENTER 1×');
          assert.equal(await id('refrainFig_'+panel).locator('.scoda-card[data-slot="2"] .scoda-badge').textContent(), 'LEAD 1×');
        }
        const mixedLead = refrainModel.order[0], mixedPartner = refrainModel.order[4];
        const mixedPartnerOnly = refrainModel.recorded[mixedPartner].filter(hz => !refrainModel.recorded[mixedLead].includes(hz));
        const mixedBeat1 = await stepRefrain(refrainModel, false, 'g');
        await stepRefrain(refrainModel, false, 'p');
        const mixedBeat3 = await stepRefrain(refrainModel, false, 'g');
        if (!touch) {
          assert(mixedPartnerOnly.length > 0, 'Repeated Outer fixture has a partner-only pitch');
          assert(mixedPartnerOnly.every(hz => frequencies(mixedBeat1).includes(hz)), 'Kept beat 1 includes partner-only pitch');
          assert(frequencies(mixedBeat3).every(hz => !mixedPartnerOnly.includes(hz)), 'Kept beat 3 omits partner-only pitch on the same repeated Outer pair');
        }
        for (const panel of ['g','p']) {
          assert.equal(await id('refrainFig_'+panel).locator('.scoda-card[data-slot="0"] .scoda-badge').textContent(), 'BOTH 2×');
          assert.equal(await id('refrainFig_'+panel).locator('.scoda-card[data-slot="2"] .scoda-badge').textContent(), 'LEAD 1×');
        }
        checkedRefrainRepeatedMixedModes = true;
        // Advance Pivot to beat 2 (slot 0 done with its played badge, beat 2 current), play 2 Refrain beats starting with Hush,
        // replace Refrain via Beat 3 Cadence, and assert both panels keep beat 2 current and slot 0's badge across 1 and 2 fresh Refrain beats!
        await stepPivot(pivotModel, false, 'g');
        const slot0Badge = await id('pivotFig_p').locator('.scoda-card[data-slot="0"] .scoda-badge').textContent();
        for (const panel of ['g','p']) {
          assert.equal(await id('pivotFig_'+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-slot'), '1');
        }
        const pivotBeforeMidPass = pivotModel;
        await stepRefrain(refrainModel, true, 'g');
        await stepRefrain(refrainModel, false, 'p');
        await stepCadence(cadenceModel, false, 'g');
        await stepCadence(cadenceModel, false, 'p');
        await stepCadence(cadenceModel, true, 'g');
        assert.equal(pivotModel, pivotBeforeMidPass, 'Replacing Refrain mid-pass keeps active Refrain Pivot');
        for (const panel of ['g','p']) {
          assert.equal(await id('pivotFig_'+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-slot'), '1');
          assert.equal(await id('pivotFig_'+panel).locator('.scoda-card[data-slot="0"] .scoda-badge').textContent(), slot0Badge);
        }
        await stepRefrain(refrainModel, false, 'p');
        for (const panel of ['g','p']) {
          assert.equal(await id('pivotFig_'+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-slot'), '1');
          assert.equal(await id('pivotFig_'+panel).locator('.scoda-card[data-slot="0"] .scoda-badge').textContent(), slot0Badge);
        }
        await stepRefrain(refrainModel, false, 'g');
        assert.equal(pivotModel, pivotBeforeMidPass, 'Two Refrain beats on replacement Refrain do not leak old passModes into Pivot');
        for (const panel of ['g','p']) {
          assert.equal(await id('pivotFig_'+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-slot'), '1');
          assert.equal(await id('pivotFig_'+panel).locator('.scoda-card[data-slot="0"] .scoda-badge').textContent(), slot0Badge);
        }
        checkedPivotMidPassNonLeak = true;
        // Finish Beat 3 of the replacement Refrain -> resets Pivot cursor from beat 2 back to beat 1!
        await stepRefrain(refrainModel, true, 'p');
        assert.notEqual(pivotModel, pivotBeforeMidPass, 'Beat 3 of replacement Refrain replaces Pivot');
        for (const panel of ['g','p']) {
          assert.equal(await id('pivotFig_'+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-slot'), '0');
        }
        assert.deepEqual(pivotModel.steps, [2, 0, 2], 'Pivot keeps reversed [Outer, Center, Outer] steps');
        assert.deepEqual(pivotModel.modes, [true, false, false], 'Pivot captures distinct Together vs Solo modes on repeated Outer pair');
        const pMixed1 = await stepPivot(pivotModel, false, 'g');
        await stepPivot(pivotModel, true, 'p');
        const pMixed3 = await stepPivot(pivotModel, false, 'g');
        const pLead = pivotModel.order[0], pPartner = pivotModel.order[4];
        const pPartnerOnly = pivotModel.recorded[pPartner].filter(hz => !pivotModel.recorded[pLead].includes(hz));
        if (!touch) {
          assert(pPartnerOnly.every(hz => frequencies(pMixed1).includes(hz)), 'Pivot beat 1 replays recorded Together partner-only pitch');
          assert(frequencies(pMixed3).every(hz => !pPartnerOnly.includes(hz)), 'Pivot beat 3 omits partner-only pitch on the same repeated Outer pair');
        }
        // Now Pivot beat 1 (Together), Kept beat 2 (Center), Pivot beat 3 (Solo), then Kept beat 1 again (restores Together & tests non-mutation!).
        const pivBeat1 = await stepPivot(pivotModel, true, 'g');
        if (!touch) assert(pPartnerOnly.every(hz => frequencies(pivBeat1).includes(hz)), 'Pivot beat 1 plays partner-only pitch');
        await stepPivot(pivotModel, false, 'p');
        await stepPivot(pivotModel, true, 'g');
        await stepPivot(pivotModel, false, 'p');
        checkedPivotRepeatedMixedModes = true;
        // Ensure a resting-partner Pivot test runs cleanly against recorded[lead] > 0 && recorded[partner] == 0:
        // In [2, 0, 2], let's check both slot 0 (Outer: beat1=Kite+Half Moon, beat5=partner?) or build a pass below.
        // Actually in performHocket below: recorded has beats 1..5 where stitches 2 & 4 match -> check slot 0/1 below too!
        // Printed stitches 2 and 4 hold the same chord, so beat 2 (call) and beat 5 (reply) fold into a unison.
        await performHocket(['Call','Call','Call','Reply'], [[0,'Both','p'],[1,'Both','g'],[2,'Solo','p']], [false, false, true], [false, false, true],
          [false, true, true, false, false]);
        // Play through the unlocked Refrain so its recorded unison pair is heard and verified, then advance Refrain through Pivot (including Pivot -> Kept non-mutation when Together)!
        for (const side of ['g','p','g']) await stepRefrain(refrainModel, false, side);
        for (const [piv, side] of [[false,'g'],[false,'p'],[true,'g'],[true,'p'],[false,'g'],[false,'p'],[false,'g']]) await stepPivot(pivotModel, piv, side);
        // That Pivot pass unlocked Mirror on [2, 0, 2] with Outer Both (Unison!) at Beat 1 -> play all 3 beats to exercise Unison & Both Mirror!
        await stepMirror(mirrorModel, true, 'g');
        await stepMirror(mirrorModel, false, 'p');
        await stepMirror(mirrorModel, false, 'g');
        // Play all 3 beats of Mirror Bloom (reversed -> Beat 3 is Outer Both Unison!) so heardBloomUnison is directly observed.
        for (const side of ['g','p','g']) await stepBloom(bloomModel, false, side);
        // Play all 3 beats of Bloom Spiral (rotated forward -> Beat 2 is Outer Both Unison!) so heardSpiralUnison is directly observed.
        for (const side of ['p','g','p']) await stepSpiral(spiralModel, false, side);
        // Play all 3 beats of Spiral Crest (rotated backward -> Beat 3 is Outer Both Unison, plus silent Rest Center) and Crest Tide (opening pair swapped) so unison & rest center are directly observed.
        for (const side of ['g','p','g']) await stepCrest(crestModel, false, side);
        for (const side of ['p','g','p']) await stepTide(tideModel, false, side);
        // Route Call,Reply,Call,Reply (+tail Call) so Beat 1 = orig[0] (Ember), Beat 3 = orig[1] (Half Moon+Ember — audible Center!), Beat 5 = orig[3] (Half Moon+Ember),
        // then pick Last,Last,Last,Last,First ([4,3,2,1,0]) so Outer puts lead=Beat 5 (Half Moon+Ember) and partner=Beat 1 (Ember) while Center=Beat 3 (Half Moon+Ember)!
        await routeHocket('Call', 'g');
        await routeHocket('Reply', 'p');
        await routeHocket('Call', 'g');
        await routeHocket('Reply', 'p');
        await routeHocket('Call', 'g');
        unfoldModel = null; echoModel = null; cadenceModel = null; refrainModel = null; pivotModel = null; mirrorModel = null; bloomModel = null; spiralModel = null; crestModel = null; tideModel = null;
        const revRecorded = [originalPitches[0], [], originalPitches[1], [], originalPitches[3]];
        const revNames = [originalNames[0], [], originalNames[1], [], originalNames[3]];
        for (const [idx, pickIdx, end] of [[0,4,'Last'],[1,3,'Last'],[2,2,'Last'],[3,1,'Last'],[4,0,'First']]) {
          await takeBeat(end, idx % 2 ? 'g' : 'p', pickIdx, revRecorded[pickIdx]);
        }
        codaModel = {order: [4,3,2,1,0], recorded: revRecorded, names: revNames, history: [null,null,null], next: 0};
        for (const [fold, mode, side] of [[0,'Both','p'],[1,'Solo','g'],[2,'Solo','p']]) {
          await musicInput('scoda', mode, side);
          codaModel.history[fold] = {both: mode === 'Both', unison: false};
          codaModel.next = (fold + 1) % 3;
        }
        unfoldModel = {order: [4,3,2,1,0], modes: [true, false], recorded: revRecorded, names: revNames, history: [null,null,null], step: 0};
        for (const [s, flip, side] of [[0,false,'g'],[1,false,'p'],[2,false,'g']]) await stepUnfold(unfoldModel, flip, side);
        echoModel = {order: [4,3,2,1,0], modes: [false, true], recorded: revRecorded, names: revNames, history: [null,null,null], cursor: 0, walk: []};
        for (const [b, side] of [[true,'p'],[false,'g'],[false,'p']]) await stepEcho(echoModel, b, side);
        assert.deepEqual(cadenceModel.steps, [0,2,0], 'Audible-partner fixture walks Center -> Outer -> Center');
        for (const side of ['g','p','g']) await stepCadence(cadenceModel, false, side);
        for (const side of ['g','p','g']) await stepRefrain(refrainModel, false, side);
        assert.deepEqual(pivotModel.steps, [0,2,0], 'Audible-partner Pivot holds [Center, Outer, Center]');
        assert.deepEqual(pivotModel.modes, [false,true,false], 'Audible-partner Pivot records Outer as Together');
        // Play Pivot Kept x 3 -> unlocks Mirror with [Center (Half Moon+Ember!), Outer Both, Center (Half Moon+Ember!)], testing Mirror BOTH symmetry first!
        await stepPivot(pivotModel, false, 'g');
        const audibleKeptFromBoth = await stepPivot(pivotModel, false, 'p');
        await stepPivot(pivotModel, false, 'g');
        await stepMirror(mirrorModel, false, 'g');
        const mirrorBothDistinct = await stepMirror(mirrorModel, true, 'p');
        await stepMirror(mirrorModel, false, 'g');
        if (!touch) {
          const audLead = revRecorded[4], audPartner = revRecorded[0];
          const audLeadOnly = audLead.filter(hz => !audPartner.includes(hz));
          const expectedBoth = [...new Set([...audLead, ...audPartner])].sort((a,b)=>a-b);
          assert(audLeadOnly.length > 0 && audPartner.length > 0, 'Both-symmetry fixture has distinct lead-only and partner pitches');
          assert.deepEqual(frequencies(mirrorBothDistinct), expectedBoth, 'Mirror on audible Both preserves both Lead and Partner symmetrically');
          assert.deepEqual(frequencies(audibleKeptFromBoth), expectedBoth);
          checkedMirrorBothSymmetric = true;
        }
        // Now play Pivot [Kept Center, Pivot PARTNER, Kept Center] -> checks audible-partner Pivot AND unlocks Mirror with [Center (Half Moon+Ember!), Outer PARTNER, Center]!
        await stepPivot(pivotModel, false, 'g');
        const audiblePivot = await stepPivot(pivotModel, true, 'p');
        await stepPivot(pivotModel, false, 'g');
        await stepPivot(pivotModel, false, 'p');
        const audibleKept = await stepPivot(pivotModel, false, 'g');
        if (!touch) {
          assert(checkedPivotAudiblePartnerIsolation, 'Pivot partner isolated audible partner and dropped lead-only pitches');
          const audLead = revRecorded[4], audPartner = revRecorded[0];
          const audLeadOnly = audLead.filter(hz => !audPartner.includes(hz));
          assert(audPartner.length > 0 && audLeadOnly.length > 0, 'Audible-partner fixture has both partner pitches and lead-only pitches');
          assert(audLeadOnly.every(hz => !frequencies(audiblePivot).includes(hz)), 'Audible-partner Pivot drops lead-only pitches');
          assert(audPartner.every(hz => frequencies(audiblePivot).includes(hz)), 'Audible-partner Pivot keeps audible partner pitches');
          assert(audLeadOnly.every(hz => frequencies(audibleKept).includes(hz)), 'Next Kept restores lead-only pitches after audible-partner Pivot');
        }
        // Pivot Mirror on [Center (Half Moon+Ember!), Outer PARTNER, Center]: Mirror on audible Center plays once, Mirror on PARTNER -> LEAD restores lead-only pitch,
        // and Kept on wrap preserves PARTNER (dropping lead-only pitch again without mutating voices)!
        const audibleCenterMirror = await stepMirror(mirrorModel, true, 'g');
        if (!touch) {
          assert.deepEqual(frequencies(audibleCenterMirror), revRecorded[2], 'Audible Mirror Center plays once');
          assert.equal(new Set(audibleCenterMirror.map(n => n.time)).size, 1, 'Audible Mirror Center shares one onset');
        }
        const mirrorSwapPartnerToLead = await stepMirror(mirrorModel, true, 'p');
        await stepMirror(mirrorModel, false, 'g');
        await stepMirror(mirrorModel, false, 'p');
        const mirrorKeptPartner = await stepMirror(mirrorModel, false, 'g');
        if (!touch) {
          const audLead = revRecorded[4], audPartner = revRecorded[0];
          const audLeadOnly = audLead.filter(hz => !audPartner.includes(hz));
          assert(audLeadOnly.every(hz => frequencies(mirrorSwapPartnerToLead).includes(hz)), 'Mirror Partner -> Lead restores lead-only pitch');
          assert(audLeadOnly.every(hz => !frequencies(mirrorKeptPartner).includes(hz)), 'Next Kept keeps Partner without mutating voices');
          assert(audPartner.every(hz => frequencies(mirrorKeptPartner).includes(hz)), 'Next Kept keeps audible Partner pitches');
          checkedMirrorPartnerToLead = true;
          checkedMirrorNonMutate = true;
        }
        // Leave Mirror cursor at Beat 3 (data-slot="2"), replace Pivot via Beat 3 Refrain while 2 old Pivot passVoices were pending:
        // stale passVoices reset and Mirror preserves beat 3 + slot 1 PARTNER 1x badge across 1 and 2 fresh Pivot beats, then Beat 3 Pivot resets Mirror to beat 1!
        const mirrorBeforeMidPass = mirrorModel;
        const mirrorSlot1Badge = await id('mirrorFig_p').locator('.scoda-card[data-slot="1"] .scoda-badge').textContent();
        for (const panel of ['g','p']) {
          assert.equal(await id('mirrorFig_'+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-slot'), '2');
        }
        for (const [hush, side] of [[false,'p'],[true,'g'],[false,'p']]) await stepRefrain(refrainModel, hush, side);
        assert.equal(mirrorModel, mirrorBeforeMidPass, 'Replacing Pivot mid-pass keeps active Pivot Mirror');
        for (const side of ['g','p']) {
          await stepPivot(pivotModel, false, side);
          assert.equal(mirrorModel, mirrorBeforeMidPass, 'Partial fresh Pivot retains Pivot Mirror');
          for (const panel of ['g','p']) {
            assert.equal(await id('mirrorFig_'+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-slot'), '2');
            assert.equal(await id('mirrorFig_'+panel).locator('.scoda-card[data-slot="1"] .scoda-badge').textContent(), mirrorSlot1Badge);
          }
        }
        checkedMirrorMidPassNonLeak = true;
        await stepPivot(pivotModel, false, 'g');
        assert.notEqual(mirrorModel, mirrorBeforeMidPass, 'Beat 3 of replacement Pivot replaces Pivot Mirror');
        for (const panel of ['g','p']) {
          assert.equal(await id('mirrorFig_'+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-slot'), '0');
        }
        await stepMirror(mirrorModel, false, 'p');
        const mirrorSwapLeadToPartner = await stepMirror(mirrorModel, true, 'g');
        // Wrap around back to Beat 2 with Kept to prove Lead -> Partner Mirror did not mutate captured LEAD voice!
        await stepMirror(mirrorModel, false, 'p');
        await stepMirror(mirrorModel, false, 'g');
        const mirrorKeptAfterLeadSwap = await stepMirror(mirrorModel, false, 'p');
        if (!touch) {
          const audLead = revRecorded[4], audPartner = revRecorded[0];
          const audLeadOnly = audLead.filter(hz => !audPartner.includes(hz));
          assert(audLeadOnly.every(hz => !frequencies(mirrorSwapLeadToPartner).includes(hz)), 'Mirror Lead -> Partner drops lead-only pitch');
          assert(audPartner.every(hz => frequencies(mirrorSwapLeadToPartner).includes(hz)), 'Mirror Lead -> Partner keeps audible partner pitch');
          assert(audLeadOnly.every(hz => frequencies(mirrorKeptAfterLeadSwap).includes(hz)), 'Next Kept after Lead -> Partner swap restores lead-only pitch');
          checkedMirrorLeadToPartner = true;
          checkedMirrorLeadNonMutate = true;
        }
        // Mirror Bloom lifecycle: advance Bloom to Beat 3 (data-slot="2"), replace Mirror via Beat 3 Pivot while 2 old Mirror passVoices were pending,
        // verify DOM/focus preservation on partial fresh Mirror beat, verify mid-pass non-leak across 1 & 2 Mirror beats, and replace Bloom on Beat 3 Mirror!
        await stepBloom(bloomModel, false, 'g');
        await stepBloom(bloomModel, false, 'p');
        const bloomBeforeMidPass = bloomModel;
        const bloomSlot1Badge = await id('bloomFig_p').locator('.scoda-card[data-slot="1"] .scoda-badge').textContent();
        for (const panel of ['g','p']) {
          assert.equal(await id('bloomFig_'+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-slot'), '2');
        }
        for (const [piv, side] of [[false,'g'],[true,'p'],[false,'g']]) await stepPivot(pivotModel, piv, side);
        assert.equal(bloomModel, bloomBeforeMidPass, 'Replacing Mirror mid-pass keeps active Mirror Bloom');
        await tap(page.getByRole('tab',{name:'Postcard Pairs',exact:true}));
        await page.evaluate(() => {
          const card = document.querySelector('#bloomFig_p .scoda-card[data-slot="2"]');
          card.focus();
          window.__focusedBloomCard = card;
          window.__bloomStatusMutations = 0;
          for (const sid of ['bloomStatus_g', 'bloomStatus_p']) {
            new MutationObserver(() => { window.__bloomStatusMutations++; })
              .observe(document.getElementById(sid), {childList: true, characterData: true, subtree: true});
          }
        });
        assert(await page.evaluate(() => document.activeElement === window.__focusedBloomCard), 'Beat 3 bloom card is focused before partial Mirror tap');
        await page.evaluate(() => { document.getElementById('mirrorKept_p').click(); });
        await tones();
        mirrorModel.history = [{both: false, partnerOnly: false, action: 'Kept', unison: false}, null, null];
        mirrorModel.passVoices = ['lead'];
        mirrorModel.index = 1;
        assert.deepEqual(await page.evaluate(() => ({
          sameFocus: document.activeElement === window.__focusedBloomCard,
          connected: window.__focusedBloomCard.isConnected,
          sameNode: document.querySelector('#bloomFig_p .scoda-card[data-slot="2"]') === window.__focusedBloomCard,
          mutations: window.__bloomStatusMutations
        })), {sameFocus: true, connected: true, sameNode: true, mutations: 0}, 'Partial Mirror tap leaves focused Bloom card and status regions untouched');
        checkedBloomFocusPreserve = true;
        await checkMirror(mirrorModel);
        await checkBloom(bloomModel);
        await stepMirror(mirrorModel, false, 'p');
        assert.equal(bloomModel, bloomBeforeMidPass, 'Two fresh Mirror beats retain Mirror Bloom without stale passVoices leak');
        for (const panel of ['g','p']) {
          assert.equal(await id('bloomFig_'+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-slot'), '2');
          assert.equal(await id('bloomFig_'+panel).locator('.scoda-card[data-slot="1"] .scoda-badge').textContent(), bloomSlot1Badge);
        }
        checkedBloomMidPassNonLeak = true;
        await stepMirror(mirrorModel, false, 'g');
        assert.notEqual(bloomModel, bloomBeforeMidPass, 'Beat 3 of replacement Mirror replaces Mirror Bloom');
        for (const panel of ['g','p']) {
          assert.equal(await id('bloomFig_'+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-slot'), '0');
        }
        // Bloom on [Center (Half Moon+Ember), Outer PARTNER, Center]: audible Center, PARTNER -> LEAD cycle, Kept preserves PARTNER!
        const audibleCenterBloom = await stepBloom(bloomModel, true, 'g');
        if (!touch) {
          assert.deepEqual(frequencies(audibleCenterBloom), revRecorded[2], 'Audible Bloom Center plays once');
          assert.equal(new Set(audibleCenterBloom.map(n => n.time)).size, 1, 'Audible Bloom Center shares one onset');
        }
        const bloomPartnerToLead = await stepBloom(bloomModel, true, 'p');
        await stepBloom(bloomModel, false, 'g');
        await stepBloom(bloomModel, false, 'p');
        const bloomKeptPartner = await stepBloom(bloomModel, false, 'g');
        await stepBloom(bloomModel, false, 'p');
        if (!touch) {
          const audLead = revRecorded[4], audPartner = revRecorded[0];
          const audLeadOnly = audLead.filter(hz => !audPartner.includes(hz));
          assert(audLeadOnly.every(hz => frequencies(bloomPartnerToLead).includes(hz)), 'Bloom Partner -> Lead restores lead-only pitch');
          assert(audLeadOnly.every(hz => !frequencies(bloomKeptPartner).includes(hz)), 'Next Kept preserves Partner without mutating voices');
          assert(audPartner.every(hz => frequencies(bloomKeptPartner).includes(hz)), 'Next Kept keeps audible Partner pitches');
          checkedBloomPartnerToLead = true;
          checkedBloomNonMutate = true;
        }
        // Unlock [Center, Outer BOTH, Center] on [4,3,2,1,0] -> test BOTH -> PARTNER drops lead-only pitch & next Kept restores it!
        for (const side of ['g','p','g']) await stepRefrain(refrainModel, false, side);
        for (const side of ['g','p','g']) await stepPivot(pivotModel, false, side);
        for (const side of ['p','g','p']) await stepMirror(mirrorModel, false, side);
        await stepBloom(bloomModel, false, 'g');
        const bloomBothToPartner = await stepBloom(bloomModel, true, 'p');
        await stepBloom(bloomModel, false, 'g');
        await stepBloom(bloomModel, false, 'p');
        const bloomKeptBoth = await stepBloom(bloomModel, false, 'g');
        if (!touch) {
          const audLead = revRecorded[4], audPartner = revRecorded[0];
          const audLeadOnly = audLead.filter(hz => !audPartner.includes(hz));
          assert(audLeadOnly.every(hz => !frequencies(bloomBothToPartner).includes(hz)), 'Bloom Both -> Partner drops lead-only pitch');
          assert(audPartner.every(hz => frequencies(bloomBothToPartner).includes(hz)), 'Bloom Both -> Partner keeps audible partner pitch');
          assert(audLeadOnly.every(hz => frequencies(bloomKeptBoth).includes(hz)), 'Next Kept preserves Both after BOTH -> PARTNER cycle');
          checkedBloomBothToPartner = true;
          checkedBloomBothNonMutate = true;
        }
        // That Bloom pass unlocked Spiral on [Outer PARTNER, Center, Center] with [4,3,2,1,0] -> test PARTNER -> BOTH adds lead-only pitch & next Kept restores PARTNER!
        const spPartnerToBoth = await stepSpiral(spiralModel, true, 'p');
        await stepSpiral(spiralModel, false, 'g');
        await stepSpiral(spiralModel, false, 'p');
        const spKeptPartnerAfter = await stepSpiral(spiralModel, false, 'g');
        if (!touch) {
          const audLead = revRecorded[4], audPartner = revRecorded[0];
          const audLeadOnly = audLead.filter(hz => !audPartner.includes(hz));
          assert(audLeadOnly.every(hz => frequencies(spPartnerToBoth).includes(hz)), 'Spiral Partner -> Both adds lead-only pitch');
          assert(audLeadOnly.every(hz => !frequencies(spKeptPartnerAfter).includes(hz)), 'Next Kept preserves Partner without mutating spiral voices');
          checkedSpiralPartnerToBoth = true;
          checkedSpiralPartnerNonMutate = true;
        }
        // Exercise Tide BOTH -> PARTNER and PARTNER -> BOTH on [4,3,2,1,0] where audLeadOnly is non-empty!
        for (const side of ['g','p','g']) await stepCrest(crestModel, false, side);
        assert.deepEqual(tideModel.steps, [2, 0, 0]);
        assert.deepEqual(tideModel.voices, ['both', 'lead', 'lead']);
        const tdBothToPartner = await stepTide(tideModel, true, 'p');
        await stepTide(tideModel, false, 'g');
        await stepTide(tideModel, false, 'p');
        const tdKeptBoth = await stepTide(tideModel, false, 'g');
        if (!touch) {
          const audLead = revRecorded[4], audPartner = revRecorded[0];
          const audLeadOnly = audLead.filter(hz => !audPartner.includes(hz));
          assert(audLeadOnly.length > 0 && audPartner.length > 0, 'BOTH -> PARTNER fixture has distinct lead-only and partner pitches');
          assert(audLeadOnly.every(hz => !frequencies(tdBothToPartner).includes(hz)), 'Tide Both -> Partner drops lead-only pitches');
          assert(audPartner.every(hz => frequencies(tdBothToPartner).includes(hz)), 'Tide Both -> Partner keeps audible partner pitches');
          assert(audLeadOnly.every(hz => frequencies(tdKeptBoth).includes(hz)), 'Next Kept restores Both after BOTH -> PARTNER ebb');
          checkedTideBothToPartner = true;
          checkedTideBothNonMutate = true;
        }
        await stepSpiral(spiralModel, false, 'p');
        await stepSpiral(spiralModel, false, 'g');
        for (const side of ['p','g','p']) await stepCrest(crestModel, false, side);
        assert.deepEqual(tideModel.steps, [2, 0, 0]);
        assert.deepEqual(tideModel.voices, ['partner', 'lead', 'lead']);
        const tdPartnerToBoth = await stepTide(tideModel, true, 'g');
        await stepTide(tideModel, false, 'p');
        await stepTide(tideModel, false, 'g');
        const tdKeptPartner = await stepTide(tideModel, false, 'p');
        if (!touch) {
          const audLead = revRecorded[4], audPartner = revRecorded[0];
          const audLeadOnly = audLead.filter(hz => !audPartner.includes(hz));
          assert(audLeadOnly.length > 0, 'PARTNER -> BOTH fixture has distinct lead-only pitches');
          assert(audLeadOnly.every(hz => frequencies(tdPartnerToBoth).includes(hz)), 'Tide Partner -> Both adds lead-only pitches');
          assert(audLeadOnly.every(hz => !frequencies(tdKeptPartner).includes(hz)), 'Next Kept preserves Partner without mutating tide voices');
          checkedTidePartnerToBoth = true;
          checkedTidePartnerNonMutate = true;
        }
        // Reverse pick order [0,1,2,3,4] puts lead=Ember & partner=Half Moon+Ember so PARTNER has a unique pitch -> test LEAD -> BOTH adds it & Kept drops it!
        await routeHocket('Call', 'g');
        await routeHocket('Reply', 'p');
        await routeHocket('Call', 'g');
        await routeHocket('Reply', 'p');
        await routeHocket('Call', 'g');
        unfoldModel = null; echoModel = null; cadenceModel = null; refrainModel = null; pivotModel = null; mirrorModel = null; bloomModel = null; spiralModel = null; crestModel = null; tideModel = null;
        for (const [idx, pickIdx, end] of [[0,0,'First'],[1,1,'First'],[2,2,'First'],[3,3,'First'],[4,4,'Last']]) {
          await takeBeat(end, idx % 2 ? 'g' : 'p', pickIdx, revRecorded[pickIdx]);
        }
        codaModel = {order: [0,1,2,3,4], recorded: revRecorded, names: revNames, history: [null,null,null], next: 0};
        for (const [fold, mode, side] of [[0,'Solo','p'],[1,'Solo','g'],[2,'Solo','p']]) {
          await musicInput('scoda', mode, side);
          codaModel.history[fold] = {both: false, unison: false};
          codaModel.next = (fold + 1) % 3;
        }
        unfoldModel = {order: [0,1,2,3,4], modes: [false, false], recorded: revRecorded, names: revNames, history: [null,null,null], step: 0};
        for (const side of ['g','p','g']) await stepUnfold(unfoldModel, false, side);
        echoModel = {order: [0,1,2,3,4], modes: [false, false], recorded: revRecorded, names: revNames, history: [null,null,null], cursor: 0, walk: []};
        for (const [b, side] of [[true,'p'],[false,'g'],[false,'p']]) await stepEcho(echoModel, b, side);
        for (const side of ['g','p','g']) await stepCadence(cadenceModel, false, side);
        for (const side of ['g','p','g']) await stepRefrain(refrainModel, false, side);
        for (const side of ['g','p','g']) await stepPivot(pivotModel, false, side);
        for (const side of ['g','p','g']) await stepMirror(mirrorModel, false, side);
        await stepBloom(bloomModel, false, 'g');
        const bloomLeadToBoth = await stepBloom(bloomModel, true, 'p');
        await stepBloom(bloomModel, false, 'g');
        await stepBloom(bloomModel, false, 'p');
        const bloomKeptAfterLeadToBoth = await stepBloom(bloomModel, false, 'g');
        if (!touch) {
          const audLead = revRecorded[0], audPartner = revRecorded[4];
          const audPartnerOnly = audPartner.filter(hz => !audLead.includes(hz));
          assert(audPartnerOnly.length > 0, 'LEAD -> BOTH fixture has partner-only pitches');
          assert(audPartnerOnly.every(hz => frequencies(bloomLeadToBoth).includes(hz)), 'Bloom Lead -> Both adds partner-only pitches');
          assert(audPartnerOnly.every(hz => !frequencies(bloomKeptAfterLeadToBoth).includes(hz)), 'Next Kept preserves Lead after LEAD -> BOTH cycle');
          checkedBloomLeadToBoth = true;
          checkedBloomLeadNonMutate = true;
        }
        // Asymmetric voice reversal check (P2): finish a dummy 3-tap Echo [1, 2, 0] so cursor lands on 2 (Outer) with walk = [],
        // then walk [2, 0, 2] and capture Mirror [Outer LEAD, Center, Outer PARTNER] on [0,1,2,3,4] -> reversed Bloom MUST play [Outer PARTNER, Center, Outer LEAD]!
        await stepEcho(echoModel, false, 'p');
        await stepEcho(echoModel, false, 'g');
        await stepEcho(echoModel, true, 'p');
        await stepEcho(echoModel, false, 'g');
        await stepEcho(echoModel, true, 'p');
        await stepEcho(echoModel, false, 'g');
        for (const side of ['g','p','g']) await stepCadence(cadenceModel, false, side);
        for (const side of ['g','p','g']) await stepRefrain(refrainModel, false, side);
        for (const [piv, side] of [[false,'g'],[false,'p'],[true,'g']]) await stepPivot(pivotModel, piv, side);
        for (const side of ['p','g','p']) await stepMirror(mirrorModel, false, side);
        assert.deepEqual(bloomModel.steps, [2, 0, 2]);
        assert.deepEqual(bloomModel.voices, ['partner', 'lead', 'lead'], 'Bloom reverses asymmetric Mirror [LEAD, Center, PARTNER] into [PARTNER, Center, LEAD]');
        const asymBeat1 = await stepBloom(bloomModel, false, 'g');
        await stepBloom(bloomModel, false, 'p');
        const asymBeat3 = await stepBloom(bloomModel, false, 'g');
        for (const panel of ['g','p']) {
          assert.equal(await id('bloomFig_'+panel).locator('.scoda-card[data-slot="0"] .scoda-badge').textContent(), 'PARTNER 1×');
          assert.equal(await id('bloomFig_'+panel).locator('.scoda-card[data-slot="2"] .scoda-badge').textContent(), 'LEAD 1×');
        }
        if (!touch) {
          const audLead = revRecorded[0], audPartner = revRecorded[4];
          const audPartnerOnly = audPartner.filter(hz => !audLead.includes(hz));
          assert(audPartnerOnly.every(hz => frequencies(asymBeat1).includes(hz)), 'Reversed Bloom beat 1 plays former Mirror beat 3 partner pitches');
          assert(audPartnerOnly.every(hz => !frequencies(asymBeat3).includes(hz)), 'Reversed Bloom beat 3 plays former Mirror beat 1 lead pitches');
        }
        checkedBloomVoiceReversal = true;
        // Bloom [Outer PARTNER, Center, Outer LEAD] rotated forward by 1 beat -> Spiral [Center, Outer LEAD, Outer PARTNER]!
        assert.deepEqual(spiralModel.steps, [0, 2, 2]);
        assert.deepEqual(spiralModel.voices, ['lead', 'lead', 'partner'], 'Spiral rotates Bloom [Outer PARTNER, Center, Outer LEAD] -> [Center, Outer LEAD, Outer PARTNER]');
        checkedSpiralRotation = true;
        const audibleCenterSpiral = await stepSpiral(spiralModel, true, 'p');
        if (!touch) {
          assert.deepEqual(frequencies(audibleCenterSpiral), revRecorded[2], 'Audible Spiral Center plays once');
          assert.equal(new Set(audibleCenterSpiral.map(n => n.time)).size, 1, 'Audible Spiral Center shares one onset');
          checkedSpiralCenter = true;
        }
        const spLeadToPartner = await stepSpiral(spiralModel, true, 'g');
        await stepSpiral(spiralModel, false, 'p');
        await stepSpiral(spiralModel, false, 'g');
        const spKeptLead = await stepSpiral(spiralModel, false, 'p');
        await stepSpiral(spiralModel, false, 'g');
        if (!touch) {
          const audLead = revRecorded[0], audPartner = revRecorded[4];
          const audPartnerOnly = audPartner.filter(hz => !audLead.includes(hz));
          assert(audPartnerOnly.every(hz => frequencies(spLeadToPartner).includes(hz)), 'Spiral Lead -> Partner adds partner-only Half Moon pitch');
          assert(audPartnerOnly.every(hz => !frequencies(spKeptLead).includes(hz)), 'Next Kept preserves Lead without mutating spiral voices');
          checkedSpiralLeadToPartner = true;
          checkedSpiralLeadNonMutate = true;
        }
        // Advance Beat 1 (Center) so Spiral sits at Beat 2 (data-slot="1"), then test DOM focus & status preservation, mid-pass Mirror replacement clearing bloomPassVoices, and BOTH -> LEAD!
        await stepSpiral(spiralModel, false, 'p');
        const spiralBeforeMidPass = spiralModel;
        const spiralSlot2Badge = await id('spiralFig_g').locator('.scoda-card[data-slot="2"] .scoda-badge').textContent();
        await tap(page.getByRole('tab',{name:'Postcard Pairs',exact:true}));
        await page.evaluate(() => {
          const card = document.querySelector('#spiralFig_p .scoda-card[data-slot="1"]');
          card.focus();
          window.__focusedSpiralCard = card;
          window.__spiralStatusMutations = 0;
          for (const sid of ['spiralStatus_g', 'spiralStatus_p']) {
            new MutationObserver(() => { window.__spiralStatusMutations++; })
              .observe(document.getElementById(sid), {childList: true, characterData: true, subtree: true});
          }
        });
        assert(await page.evaluate(() => document.activeElement === window.__focusedSpiralCard), 'Beat 2 spiral card is focused before partial Bloom tap');
        await page.evaluate(() => { document.getElementById('bloomCycle_p').click(); });
        await tones();
        bloomModel.history = [{both: false, partnerOnly: false, action: 'Bloom', unison: false}, null, null];
        bloomModel.passVoices = ['lead'];
        bloomModel.index = 1;
        assert.deepEqual(await page.evaluate(() => ({
          sameFocus: document.activeElement === window.__focusedSpiralCard,
          connected: window.__focusedSpiralCard.isConnected,
          sameNode: document.querySelector('#spiralFig_p .scoda-card[data-slot="1"]') === window.__focusedSpiralCard,
          mutations: window.__spiralStatusMutations
        })), {sameFocus: true, connected: true, sameNode: true, mutations: 0}, 'Partial Bloom tap leaves focused Spiral card and status regions untouched');
        checkedSpiralFocusPreserve = true;
        await checkBloom(bloomModel);
        await checkSpiral(spiralModel);
        // Play Beat 2 of Bloom (bloomPassVoices = ['lead', 'lead']), then replace Bloom via 3 Mirror beats -> must clear stale bloomPassVoices!
        await stepBloom(bloomModel, false, 'g');
        for (const side of ['g','p','g']) await stepMirror(mirrorModel, false, side);
        assert.equal(spiralModel, spiralBeforeMidPass, 'Replacing Bloom clears stale bloomPassVoices and retains active Spiral');
        // Play Beats 1-2 of replacement Bloom (`false`, `false`) -> still no Spiral replacement, then Beat 3 (`true`: LEAD -> BOTH!) resets Spiral Beat 2 -> Beat 1!
        await stepBloom(bloomModel, false, 'p');
        await stepBloom(bloomModel, false, 'g');
        assert.equal(spiralModel, spiralBeforeMidPass, 'Two Bloom beats on replacement Bloom do not leak stale bloomPassVoices into Spiral');
        for (const panel of ['g','p']) {
          assert.equal(await id('spiralFig_'+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-slot'), '1');
          assert.equal(await id('spiralFig_'+panel).locator('.scoda-card[data-slot="2"] .scoda-badge').textContent(), spiralSlot2Badge);
        }
        checkedSpiralMidPassNonLeak = true;
        await stepBloom(bloomModel, true, 'p');
        assert.notEqual(spiralModel, spiralBeforeMidPass, 'Beat 3 of replacement Bloom replaces Spiral and resets cursor to Beat 1');
        assert.deepEqual(spiralModel.voices, ['lead', 'both', 'partner'], 'Cleared passVoices yields [Center, Outer BOTH, Outer PARTNER]');
        await stepSpiral(spiralModel, false, 'g');
        const spBothToLead = await stepSpiral(spiralModel, true, 'p');
        await stepSpiral(spiralModel, false, 'g');
        await stepSpiral(spiralModel, false, 'p');
        const spKeptBoth = await stepSpiral(spiralModel, false, 'g');
        if (!touch) {
          const audLead = revRecorded[0], audPartner = revRecorded[4];
          const audPartnerOnly = audPartner.filter(hz => !audLead.includes(hz));
          assert(audPartnerOnly.every(hz => !frequencies(spBothToLead).includes(hz)), 'Spiral Both -> Lead drops partner-only pitch');
          assert(audPartnerOnly.every(hz => frequencies(spKeptBoth).includes(hz)), 'Next Kept restores Both after BOTH -> LEAD cycle');
          checkedSpiralBothToLead = true;
          checkedSpiralBothNonMutate = true;
        }
        // Finish Beat 3 of Spiral -> unlocks Spiral Crest rotated backward [Outer PARTNER, Center, Outer BOTH], then play Beat 1 so Bloom, Spiral, and Crest all hold slot 1!
        await stepSpiral(spiralModel, false, 'p');
        assert(crestModel, 'Beat 3 of Bloom Spiral unlocks Spiral Crest');
        assert.deepEqual(crestModel.steps, [2, 0, 2], 'Spiral Crest rotates Spiral steps [0, 2, 2] backward to [2, 0, 2]');
        assert.deepEqual(crestModel.voices, ['partner', 'lead', 'both'], 'Spiral Crest rotates Spiral voices [lead, both, partner] backward to [partner, lead, both]');
        checkedCrestRotation = true;
        const crPartnerToBoth = await stepCrest(crestModel, true, 'p');
        const crCenter = await stepCrest(crestModel, true, 'g');
        const crBothToLead = await stepCrest(crestModel, true, 'p');
        assert(tideModel, 'Beat 3 of Spiral Crest unlocks Crest Tide');
        assert.deepEqual(tideModel.steps, [0, 2, 2], 'Crest Tide swaps Crest opening pair [2, 0, 2] to [0, 2, 2]');
        assert.deepEqual(tideModel.voices, ['lead', 'both', 'lead'], 'Crest Tide swaps played Crest voices [both, lead, lead] to [lead, both, lead]');
        checkedTideSwap = true;
        const crKeptPartner = await stepCrest(crestModel, false, 'g');
        if (!touch) {
          const audLead = revRecorded[0], audPartner = revRecorded[4];
          const audLeadOnly = audLead.filter(hz => !audPartner.includes(hz));
          const audPartnerOnly = audPartner.filter(hz => !audLead.includes(hz));
          assert(audLeadOnly.every(hz => frequencies(crPartnerToBoth).includes(hz)), 'Crest Partner -> Both lifts to Both');
          assert.deepEqual(frequencies(crCenter), revRecorded[2], 'Crest Center stays single');
          assert(audPartnerOnly.every(hz => !frequencies(crBothToLead).includes(hz)), 'Crest Both -> Lead lowers to Lead');
          assert(audLeadOnly.every(hz => !frequencies(crKeptPartner).includes(hz)), 'Next Kept preserves Partner without mutating crest voices');
          checkedCrestPartnerToBoth = true;
          checkedCrestBothToLead = true;
          checkedCrestLeadToBoth = true;
          checkedCrestNonMutate = true;
        }
        // Test Tide audible Center, LEAD -> BOTH swell and non-mutation on [0,1,2,3,4], then advance Tide to nonzero slot 1!
        const tdCenter = await stepTide(tideModel, true, 'p');
        await stepTide(tideModel, false, 'g');
        const tdLeadToBoth = await stepTide(tideModel, true, 'p');
        await stepTide(tideModel, false, 'g');
        await stepTide(tideModel, false, 'p');
        const tdKeptLead = await stepTide(tideModel, false, 'g');
        if (!touch) {
          const audLead = revRecorded[0], audPartner = revRecorded[4];
          const audPartnerOnly = audPartner.filter(hz => !audLead.includes(hz));
          assert.deepEqual(frequencies(tdCenter), revRecorded[2], 'Audible Tide Center plays once');
          assert.equal(new Set(tdCenter.map(n => n.time)).size, 1, 'Audible Tide Center shares one onset');
          assert(audPartnerOnly.length > 0, 'LEAD -> BOTH fixture has distinct partner-only pitches');
          assert(audPartnerOnly.every(hz => frequencies(tdLeadToBoth).includes(hz)), 'Tide Lead -> Both adds partner-only pitches');
          assert(audPartnerOnly.every(hz => !frequencies(tdKeptLead).includes(hz)), 'Next Kept preserves Lead without mutating tide voices');
          checkedTideCenter = true;
          checkedTideLeadToBoth = true;
          checkedTideLeadNonMutate = true;
        }
        await stepTide(tideModel, false, 'p');
        assert.equal(tideModel.index, 1, 'Tide sits at nonzero slot 1 before spool refill, focus preservation and mid-pass replacement');
        // Snapshot the rendered Tide boards (cards, badges, cursor, status, hidden) so retention is proven from the page, not the harness model.
        const tideDom = () => page.evaluate(() => ['g','p'].map(p => ({
          fig: document.getElementById('tideFig_'+p).innerHTML,
          status: document.getElementById('tideStatus_'+p).textContent,
          hidden: document.getElementById('tideBoard_'+p).hidden,
          slot: document.querySelector('#tideFig_'+p+' .scoda-card[aria-current=step]')?.dataset.slot ?? null
        })));
        // A partial Hocket Spool refill (2 of 5 picks) with Tide at slot 1 keeps the Tide board, its cursor, and its playback.
        const tideBeforeRefill = await tideDom();
        assert.deepEqual(tideBeforeRefill.map(p => p.slot), ['1','1'], 'Tide cursor is at slot 1 before the partial spool refill');
        await takeBeat('Last', 'g', 4, revRecorded[4]);
        await takeBeat('First', 'p', 0, revRecorded[0]);
        assert.deepEqual(await tideDom(), tideBeforeRefill, 'A partial spool refill leaves the rendered Crest Tide boards, cursor and status untouched');
        await checkTide(tideModel);
        for (const side of ['g','p','g']) await stepTide(tideModel, false, side);
        assert.equal(tideModel.index, 1, 'A full Kept Tide cycle after the partial refill wraps back to slot 1');
        for (const panel of ['g','p']) {
          assert.equal(await id('tideFig_'+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-slot'), '1', 'Tide plays through the partial refill and returns to slot 1 on '+panel);
        }
        checkedTideSpoolRefill = true;
        const tideDomBeforeMidPass = await tideDom();
        const tideVoicesBeforeMidPass = tideModel.voices.slice();
        const tideSlot2Badge = await id('tideFig_g').locator('.scoda-card[data-slot="2"] .scoda-badge').textContent();
        await tap(page.getByRole('tab',{name:'Postcard Pairs',exact:true}));
        await page.evaluate(() => {
          const card = document.querySelector('#tideFig_p .scoda-card[data-slot="1"]');
          card.focus();
          window.__focusedTideCard = card;
          window.__tideStatusMutations = 0;
          for (const sid of ['tideStatus_g', 'tideStatus_p']) {
            new MutationObserver(() => { window.__tideStatusMutations++; })
              .observe(document.getElementById(sid), {childList: true, characterData: true, subtree: true});
          }
        });
        assert(await page.evaluate(() => document.activeElement === window.__focusedTideCard), 'Beat 2 tide card is focused before partial Spiral Crest tap');
        await page.evaluate(() => { document.getElementById('crestCycle_p').click(); });
        await tones();
        crestModel.history[1] = {both: false, partnerOnly: false, action: 'Crest', unison: false};
        crestModel.passVoices = ['partner', 'lead'];
        crestModel.index = 2;
        assert.deepEqual(await page.evaluate(() => ({
          sameFocus: document.activeElement === window.__focusedTideCard,
          connected: window.__focusedTideCard.isConnected,
          sameNode: document.querySelector('#tideFig_p .scoda-card[data-slot="1"]') === window.__focusedTideCard,
          mutations: window.__tideStatusMutations
        })), {sameFocus: true, connected: true, sameNode: true, mutations: 0}, 'Partial Spiral Crest tap leaves focused Tide card and status regions untouched');
        checkedTideFocusPreserve = true;
        await checkCrest(crestModel);
        await checkTide(tideModel);
        // Complete Bloom Spiral beat 3 replacing Spiral Crest -> Tide and slot 1 survive unchanged, stale crestPassVoices cleared!
        for (const side of ['g','p','g']) await stepSpiral(spiralModel, false, side);
        assert.deepEqual(await tideDom(), tideDomBeforeMidPass, 'Bloom Spiral beat 3 replacing Spiral Crest leaves the rendered Crest Tide boards, slot 1 cursor and status untouched');
        for (const panel of ['g','p']) {
          assert.equal(await id('tideFig_'+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-slot'), '1');
        }
        // The abandoned Crest prefix played ['partner', 'lead']; the replacement pass opens with a Crest swell ['both', 'lead'] so stale voice reuse is visible.
        assert.deepEqual(crestModel.voices, ['partner', 'lead', 'both'], 'Replacement Spiral Crest captures [Outer PARTNER, Center, Outer BOTH]');
        await stepCrest(crestModel, true, 'p');
        await stepCrest(crestModel, false, 'g');
        assert.deepEqual(crestModel.passVoices, ['both', 'lead'], 'Replacement Crest opening voices differ from the abandoned [partner, lead] prefix');
        assert.deepEqual(await tideDom(), tideDomBeforeMidPass, 'Two Crest beats on replacement Crest do not leak stale crestPassVoices into the rendered Crest Tide');
        for (const panel of ['g','p']) {
          assert.equal(await id('tideFig_'+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-slot'), '1');
          assert.equal(await id('tideFig_'+panel).locator('.scoda-card[data-slot="2"] .scoda-badge').textContent(), tideSlot2Badge);
        }
        checkedTideMidPassNonLeak = true;
        // Beat 3 of DIFFERENT Crest pass with varied voices replaces Tide and resets cursor from slot 1 to slot 0!
        await stepCrest(crestModel, false, 'p');
        assert.notDeepEqual(await tideDom(), tideDomBeforeMidPass, 'Beat 3 of replacement Crest re-renders Crest Tide from the new pass');
        assert.equal(tideModel.index, 0);
        assert.deepEqual(tideModel.steps, [0, 2, 2]);
        assert.deepEqual(tideModel.voices, ['lead', 'both', 'both'], 'Replacement Crest [both, lead, both] swaps into Tide voices [lead, both, both]');
        assert.notDeepEqual(tideModel.voices, tideVoicesBeforeMidPass);
        for (const panel of ['g','p']) {
          assert.equal(await id('tideFig_'+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-slot'), '0', 'Replacement Tide resets its cursor from slot 1 to slot 0 on '+panel);
          // Stale [partner, lead] reuse would render beat 2 as PARTNER 1×; the new pass renders BOTH 2× on both Outer beats.
          assert.deepEqual(await id('tideFig_'+panel).locator('.scoda-card .scoda-badge').allTextContents(), ['CENTER 1×', 'BOTH 2×', 'BOTH 2×'], 'Replacement Tide badges reflect the new Crest pass on '+panel);
        }
        checkedTideReplacementVoices = true;
        // Advance Spiral, Crest, and Tide to slot 1 so ALL FOUR sit at slot 1 during partial Hocket beats 1-4!
        await stepCrest(crestModel, false, 'g');
        await stepTide(tideModel, false, 'p');
        await stepSpiral(spiralModel, false, 'g');
        // Hocket 1-4 beat retention & Beat-5 clearing check while Bloom, Spiral, Crest, and Tide are ALL unlocked at Beat 2 (data-slot="1")!
        await stepBloom(bloomModel, false, 'p');
        for (const [choice, side] of [['Call','g'],['Reply','p'],['Call','g'],['Reply','p']]) {
          await routeHocket(choice, side);
          assert(await id('bloomBoard_'+side).isVisible(), 'Partial Hocket ('+choice+') keeps Mirror Bloom visible on active tab '+side);
          assert(await id('spiralBoard_'+side).isVisible(), 'Partial Hocket ('+choice+') keeps Bloom Spiral visible on active tab '+side);
          assert(await id('tideBoard_'+side).isVisible(), 'Partial Hocket ('+choice+') keeps Crest Tide visible on active tab '+side);
          for (const panel of ['g','p']) {
            assert.equal(await id('bloomBoard_'+panel).getAttribute('hidden'), null, 'Partial Hocket ('+choice+') retains active Mirror Bloom on '+panel);
            assert.equal(await id('bloomFig_'+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-slot'), '1');
            assert.equal(await id('spiralBoard_'+panel).getAttribute('hidden'), null, 'Partial Hocket ('+choice+') retains active Bloom Spiral on '+panel);
            assert.equal(await id('spiralFig_'+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-slot'), '1');
            assert.equal(await id('crestBoard_'+panel).getAttribute('hidden'), null, 'Partial Hocket ('+choice+') retains active Spiral Crest on '+panel);
            assert.equal(await id('crestFig_'+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-slot'), '1');
            assert.equal(await id('tideBoard_'+panel).getAttribute('hidden'), null, 'Partial Hocket ('+choice+') retains active Crest Tide on '+panel);
            assert.equal(await id('tideFig_'+panel).locator('.scoda-card[aria-current=step]').getAttribute('data-slot'), '1');
          }
        }
        await stepBloom(bloomModel, false, 'g');
        await stepSpiral(spiralModel, false, 'p');
        await stepCrest(crestModel, false, 'g');
        await stepTide(tideModel, false, 'p');
        await routeHocket('Call', 'g');
        for (const panel of ['g','p']) {
          assert.equal(await id('bloomBoard_'+panel).getAttribute('hidden'), '', 'Beat 5 Hocket sets hidden on bloomBoard_'+panel);
          assert(await id('bloomBoard_'+panel).isHidden(), 'Beat 5 Hocket clears active Mirror Bloom on '+panel);
          assert.equal(await id('spiralBoard_'+panel).getAttribute('hidden'), '', 'Beat 5 Hocket sets hidden on spiralBoard_'+panel);
          assert(await id('spiralBoard_'+panel).isHidden(), 'Beat 5 Hocket clears active Bloom Spiral on '+panel);
          assert.equal(await id('crestBoard_'+panel).getAttribute('hidden'), '', 'Beat 5 Hocket sets hidden on crestBoard_'+panel);
          assert(await id('crestBoard_'+panel).isHidden(), 'Beat 5 Hocket clears active Spiral Crest on '+panel);
          assert.equal(await id('tideBoard_'+panel).getAttribute('hidden'), '', 'Beat 5 Hocket sets hidden on tideBoard_'+panel);
          assert(await id('tideBoard_'+panel).isHidden(), 'Beat 5 Hocket clears active Crest Tide on '+panel);
        }
        unfoldModel = null; echoModel = null; cadenceModel = null; refrainModel = null; pivotModel = null; mirrorModel = null; bloomModel = null; spiralModel = null; crestModel = null; tideModel = null;
        checkedBloomHocketBoundary = true;
        checkedSpiralHocketBoundary = true;
        checkedCrestHocketBoundary = true;
        checkedTideHocketBoundary = true;
        assert(heardUnison, 'An identical Together pair is labelled UNISON 1×');
        assert(heardUnfoldUnison, 'Coda Unfold labels an identical played pair UNISON 1×');
        assert(testedUnfoldRestCenter, 'Coda Unfold handles a silent Rest center');
        assert(heardEchoUnison, 'Unfold Echo labels an identical played pair UNISON 1×');
        assert(testedEchoRestCenter, 'Unfold Echo handles a silent Rest center');
        assert(heardCadenceUnison, 'Echo Cadence labels an identical played pair UNISON 1×');
        assert(testedCadenceRestCenter, 'Echo Cadence handles a silent Rest center');
        assert(heardRefrainUnison, 'Cadence Refrain labels an identical played pair UNISON 1×');
        assert(testedRefrainRestCenter, 'Cadence Refrain handles a silent Rest center');
        // Muted touch runs record no tones, so the partner-pitch checks can only run with sound on.
        if (!touch) {
          assert(checkedCadenceSoloNonLeak, 'A kept Solo cadence beat was checked against a partner with its own pitch');
          assert(checkedCadenceAccentOverride, 'Accent pair was checked adding a Solo partner with its own pitch');
          assert(checkedRefrainHushDrop, 'Hush pair was checked dropping a partner-only pitch');
          assert(checkedRefrainHushNonMutate, 'Next Kept refrain restored partner-only pitch after Hush');
        }
        assert(checkedCadenceAccentCenter, 'Accent on a Center beat still plays it once');
        assert(checkedCadenceRestPairAccent, 'Accent on two resting picks stays silent with BOTH 2×');
        assert(heardCadenceAccentUnison, 'Accent on shared pitches is labelled UNISON 1×');
        assert(checkedCadenceGuest, 'A second page was checked for Echo Cadence isolation');
        assert(checkedRefrainHushCenter, 'Hush on a Center beat still plays it once');
        assert(checkedRefrainFocusPreserve, 'Partial Cadence tap preserved Refrain DOM focus and status');
        assert(checkedRefrainMidPassNonLeak, 'Mid-pass Cadence replacement did not leak old passModes into Refrain');
        assert(checkedRefrainRepeatedMixedModes, 'Repeated Outer pair held distinct Together and Solo per-beat modes in Refrain');
        assert(checkedRefrainGuest, 'A second page was checked for Cadence Refrain isolation');
        assert(heardPivotUnison, 'Refrain Pivot labels an identical played pair UNISON 1×');
        assert(testedPivotRestCenter, 'Refrain Pivot handles a silent Rest center');
        if (!touch) {
          assert(checkedPivotPartnerIsolation, 'Pivot partner isolates partner-only pitches and drops lead-only pitches');
          assert(checkedPivotNonMutate, 'Next Kept pivot restored lead-only pitches after Pivot');
        }
        assert(checkedPivotCenter, 'Pivot on a Center beat still plays it once');
        assert(checkedPivotFocusPreserve, 'Partial Refrain tap preserved Pivot DOM focus and status');
        assert(checkedPivotMidPassNonLeak, 'Mid-pass Refrain replacement did not leak old passModes into Pivot');
        assert(checkedPivotRepeatedMixedModes, 'Repeated Outer pair held distinct Together and Solo per-beat modes in Pivot');
        assert(checkedPivotGuest, 'A second page was checked for Refrain Pivot isolation');
        assert(heardMirrorUnison, 'Pivot Mirror labels an identical played pair UNISON 1×');
        assert(testedMirrorRestCenter, 'Pivot Mirror handles a silent Rest center');
        assert(checkedMirrorUpcomingPartner, 'Pivot Mirror renders PARTNER 1x on unplayed Partner beats');
        assert(checkedMirrorFocusPreserve, 'Partial Pivot tap preserved Mirror DOM focus and status');
        assert(checkedMirrorMidPassNonLeak, 'Mid-pass Pivot replacement did not leak old passVoices into Mirror');
        assert(checkedMirrorGuest, 'A second page was checked for Pivot Mirror isolation');
        if (!touch) {
          assert(checkedMirrorCenter, 'Mirror on an audible Center beat plays once');
          assert(checkedMirrorBothSymmetric, 'Mirror on Both keeps Both symmetrically');
          assert(checkedMirrorPartnerToLead, 'Mirror Partner -> Lead restores lead-only pitches');
          assert(checkedMirrorLeadToPartner, 'Mirror Lead -> Partner drops lead-only pitches and keeps audible partner');
          assert(checkedMirrorNonMutate, 'Next Kept preserved captured Partner voice without mutation');
          assert(checkedMirrorLeadNonMutate, 'Next Kept preserved captured Lead voice after Mirror swap without mutation');
        }
        assert(heardBloomUnison, 'Mirror Bloom labels an identical played pair UNISON 1×');
        assert(testedBloomRestCenter, 'Mirror Bloom handles a silent Rest center');
        assert(checkedBloomUpcomingPartner, 'Mirror Bloom renders PARTNER 1x on unplayed Partner beats');
        assert(checkedBloomFocusPreserve, 'Partial Mirror tap preserved Bloom DOM focus and status');
        assert(checkedBloomMidPassNonLeak, 'Mid-pass Mirror replacement did not leak old passVoices into Bloom');
        assert(checkedBloomGuest, 'A second page was checked for Mirror Bloom isolation');
        assert(checkedBloomVoiceReversal, 'Asymmetric Mirror [LEAD, Center, PARTNER] reversed into [PARTNER, Center, LEAD] in Bloom');
        assert(checkedBloomHocketBoundary, 'Beats 1-4 of Signal Hocket retained Mirror Bloom cursor and Beat 5 cleared it');
        if (!touch) {
          assert(checkedBloomCenter, 'Bloom on an audible Center beat plays once');
          assert(checkedBloomPartnerToLead, 'Bloom Partner -> Lead restores lead-only pitches');
          assert(checkedBloomBothToPartner, 'Bloom Both -> Partner drops lead-only pitches and keeps audible partner');
          assert(checkedBloomLeadToBoth, 'Bloom Lead -> Both adds partner-only pitches');
          assert(checkedBloomNonMutate, 'Next Kept preserved captured Partner voice without mutation');
          assert(checkedBloomBothNonMutate, 'Next Kept preserved captured Both voice without mutation');
          assert(checkedBloomLeadNonMutate, 'Next Kept preserved captured Lead voice without mutation');
        }
        assert(heardSpiralUnison, 'Bloom Spiral labels an identical played pair UNISON 1×');
        assert(testedSpiralRestCenter, 'Bloom Spiral handles a silent Rest center');
        assert(checkedSpiralUpcomingPartner, 'Bloom Spiral renders PARTNER 1x on unplayed Partner beats');
        assert(checkedSpiralFocusPreserve, 'Partial Bloom tap preserved Spiral DOM focus and status');
        assert(checkedSpiralMidPassNonLeak, 'Mid-pass Mirror replacement did not leak old bloomPassVoices into Spiral');
        assert(checkedSpiralGuest, 'A second page was checked for Bloom Spiral isolation');
        assert(checkedSpiralRotation, 'Bloom Spiral rotates Bloom [Outer PARTNER, Center, Outer LEAD] forward by 1 beat to [Center, Outer LEAD, Outer PARTNER]');
        assert(checkedSpiralHocketBoundary, 'Beats 1-4 of Signal Hocket retained Bloom Spiral cursor and Beat 5 cleared it');
        if (!touch) {
          assert(checkedSpiralCenter, 'Spiral on an audible Center beat plays once');
          assert(checkedSpiralLeadToPartner, 'Spiral Lead -> Partner adds partner-only pitches');
          assert(checkedSpiralPartnerToBoth, 'Spiral Partner -> Both adds lead-only pitches');
          assert(checkedSpiralBothToLead, 'Spiral Both -> Lead drops partner-only pitches');
          assert(checkedSpiralLeadNonMutate, 'Next Kept preserved captured Lead voice without mutation');
          assert(checkedSpiralPartnerNonMutate, 'Next Kept preserved captured Partner voice without mutation');
          assert(checkedSpiralBothNonMutate, 'Next Kept preserved captured Both voice without mutation');
        }
        console.log('PASS Spool Coda visual grammar: three side-by-side cards, done/active/upcoming borders and icons, lead/partner nodes, rest diamonds, double bridge, LEAD/BOTH/UNISON/FINAL badges, card reading without advancing.');
        console.log('PASS Coda Unfold: 3rd-fold unlock, Center -> Inner -> Outer kept/flipped, unison, rest, card tap/Enter ARIA, partial retention, 3-fold replacement.');
        console.log('PASS Unfold Echo: 3rd-step unlock, forward/backward wrap, recorded modes, unison, rest, card tap/Enter/Space ARIA, partial retention, 3-step replacement.');
        console.log('PASS Echo Cadence: 3-tap non-linear walk [0, 1, 0], Kept vs Accent, Solo partner non-leak, unison, rest, known participation, card tap/Enter/Space ARIA, partial retention, 3-tap replacement.');
        console.log('PASS Cadence Refrain: 3rd-cadence-beat reverse unlock, per-beat modes, Kept vs Hush non-mutation, unison, rest, DOM/focus preservation, mid-pass non-leak, guest isolation, replacement and clearing.');
        console.log('PASS Refrain Pivot: 3rd-refrain-beat unlock, per-beat modes, Kept vs Pivot partner isolation without mutation, unison, rest, DOM/focus preservation, mid-pass non-leak, guest isolation, replacement and clearing.');
        console.log('PASS Pivot Mirror: 3rd-pivot-beat unlock, 3-state voices, Kept vs Mirror Lead <-> Partner swap and Both symmetry without mutation, DOM/focus preservation, mid-pass non-leak, guest isolation, replacement and clearing.');
        console.log('PASS Mirror Bloom: 3rd-mirror-beat reverse unlock, 3-state voices, Kept vs Bloom Lead -> Both -> Partner cycle without mutation, DOM/focus preservation, mid-pass non-leak, guest isolation, replacement and clearing.');
        assert(checkedCrestUpcomingPartner, 'Spiral Crest renders PARTNER 1x on unplayed Partner beats');
        assert(checkedCrestGuest, 'A second page was checked for Spiral Crest isolation');
        assert(checkedCrestRotation, 'Spiral Crest rotates Bloom Spiral backward by 1 beat');
        assert(checkedCrestHocketBoundary, 'Beats 1-4 of Signal Hocket retained Spiral Crest cursor and Beat 5 cleared it');
        if (!touch) {
          assert(checkedCrestCenter, 'Crest on an audible Center beat plays once');
          assert(checkedCrestPartnerToBoth, 'Crest Partner -> Both lifts to Both');
          assert(checkedCrestBothToLead, 'Crest Both -> Lead lowers to Lead');
          assert(checkedCrestNonMutate, 'Next Kept preserved captured voice without mutation');
        }
        assert(heardTideUnison, 'Crest Tide labels an identical played pair UNISON 1×');
        assert(testedTideRestCenter, 'Crest Tide handles a silent Rest center');
        assert(checkedTideUpcomingPartner, 'Crest Tide renders PARTNER 1x on unplayed Partner beats');
        assert(checkedTideFocusPreserve, 'Partial Spiral Crest tap preserved Tide DOM focus and status');
        assert(checkedTideMidPassNonLeak, 'Mid-pass Bloom Spiral replacement did not leak old crestPassVoices into Tide');
        assert(checkedTideGuest, 'A second page was checked for Crest Tide isolation');
        assert(checkedTideSwap, 'Crest Tide swaps Spiral Crest opening pair (2, 1, 3)');
        assert(checkedTideHocketBoundary, 'Beats 1-4 of Signal Hocket retained Crest Tide cursor and Beat 5 cleared it');
        assert(tidePasses.length >= 2, 'Crest Tide was replaced by a second Spiral Crest pass');
        assert(checkedTideSpoolRefill, 'A partial Hocket Spool refill retained Crest Tide at slot 1 and its playback');
        assert(checkedTideReplacementVoices, 'Replacement Crest pass with different opening voices re-rendered Tide badges');
        if (!touch) {
          assert(checkedTideButtonFocus, 'Crest Tide playback buttons retain focus');
          assert(checkedTideCenter, 'Tide on an audible Center beat plays once');
          assert(checkedTideLeadToBoth, 'Tide Lead -> Both swells to Both');
          assert(checkedTidePartnerToBoth, 'Tide Partner -> Both swells to Both');
          assert(checkedTideBothToPartner, 'Tide Both -> Partner ebbs to Partner');
          assert(checkedTideLeadNonMutate, 'Next Kept preserved captured Lead voice without mutation');
          assert(checkedTidePartnerNonMutate, 'Next Kept preserved captured Partner voice without mutation');
          assert(checkedTideBothNonMutate, 'Next Kept preserved captured Both voice without mutation');
        }
        console.log('PASS Bloom Spiral: 3rd-bloom-beat rotated unlock, 3-state voices, Kept vs Spiral Lead -> Partner -> Both cycle without mutation, DOM/focus preservation, mid-pass non-leak, guest isolation, replacement and clearing.');
        console.log('PASS Spiral Crest: 3rd-spiral-beat backward-rotated unlock, 3-state voices, Kept vs Crest Lead/Partner -> Both and Both -> Lead lift without mutation, guest isolation, replacement and clearing.');
        console.log('PASS Crest Tide: 3rd-crest-beat opening-pair swap unlock, 3-state voices, Kept vs Tide Lead/Partner -> Both and Both -> Partner ebb without mutation, unison, rest, button/card focus preservation, mid-pass non-leak, guest isolation, replacement and clearing.');
        assert.deepEqual(await handCursor(),portableBefore,'Performing both phrases preserves the printed reader');
        // Re-unlock through Mirror Bloom so Bloom Spiral is visibly active immediately before restarting Stitch Signals.
        for (const [idx, pickIdx, end] of [[0,0,'First'],[1,1,'First'],[2,2,'First'],[3,3,'First'],[4,4,'Last']]) {
          await takeBeat(end, idx % 2 ? 'g' : 'p', pickIdx, revRecorded[pickIdx]);
        }
        codaModel = {order: [0,1,2,3,4], recorded: revRecorded, names: revNames, history: [null,null,null], next: 0};
        for (const [fold, mode, side] of [[0,'Solo','p'],[1,'Solo','g'],[2,'Solo','p']]) {
          await musicInput('scoda', mode, side);
          codaModel.history[fold] = {both: false, unison: false};
          codaModel.next = (fold + 1) % 3;
        }
        unfoldModel = {order: [0,1,2,3,4], modes: [false, false], recorded: revRecorded, names: revNames, history: [null,null,null], step: 0};
        for (const side of ['g','p','g']) await stepUnfold(unfoldModel, false, side);
        echoModel = {order: [0,1,2,3,4], modes: [false, false], recorded: revRecorded, names: revNames, history: [null,null,null], cursor: 0, walk: []};
        for (const [b, side] of [[true,'p'],[false,'g'],[false,'p']]) await stepEcho(echoModel, b, side);
        for (const side of ['g','p','g']) await stepCadence(cadenceModel, false, side);
        for (const side of ['g','p','g']) await stepRefrain(refrainModel, false, side);
        for (const side of ['g','p','g']) await stepPivot(pivotModel, false, side);
        for (const side of ['g','p','g']) await stepMirror(mirrorModel, false, side);
        for (const side of ['g','p','g']) await stepBloom(bloomModel, false, side);
        for (const side of ['g','p','g']) await stepSpiral(spiralModel, false, side);
        for (const side of ['g','p','g']) await stepCrest(crestModel, false, side);
        await stepTide(tideModel, false, 'g');
        assert(await id('spiralBoard_g').isVisible(), 'Bloom Spiral is visibly active immediately before Stitch Signals restart');
        assert(await id('crestBoard_g').isVisible(), 'Spiral Crest is visibly active immediately before Stitch Signals restart');
        assert(await id('tideBoard_g').isVisible(), 'Crest Tide is visibly active immediately before Stitch Signals restart');
        for (const panel of ['g','p']) {
          assert.equal(await id('spiralBoard_'+panel).getAttribute('hidden'), null, 'spiralBoard_'+panel+' is unlocked before Stitch Signals restart');
          assert.equal(await id('crestBoard_'+panel).getAttribute('hidden'), null, 'crestBoard_'+panel+' is unlocked before Stitch Signals restart');
          assert.equal(await id('tideBoard_'+panel).getAttribute('hidden'), null, 'tideBoard_'+panel+' is unlocked before Stitch Signals restart');
        }
        await signal('Listen','g');
        codaModel = null; unfoldModel = null; echoModel = null; cadenceModel = null; refrainModel = null; pivotModel = null; mirrorModel = null; bloomModel = null; spiralModel = null; crestModel = null; tideModel = null;
        assert.equal(await id('signalFig_p').locator('[data-phase=matched]').count(),0);
        assert(await id('spoolBoard_g').isHidden(), 'Restarting the flags clears the captured phrase');
        assert(await id('scodaBoard_g').isHidden(),'Restarting the flags clears the coda');
        assert(await id('unfoldBoard_g').isHidden(),'Restarting the flags clears Coda Unfold');
        for (const panel of ['g','p']) {
          assert.equal(await id('echoBoard_'+panel).getAttribute('hidden'), '', 'Restarting the flags hides echoBoard_'+panel);
          assert(await id('echoBoard_'+panel).isHidden(),'Restarting the flags clears Unfold Echo on '+panel);
          assert.equal(await id('cadenceBoard_'+panel).getAttribute('hidden'), '', 'Restarting the flags hides cadenceBoard_'+panel);
          assert(await id('cadenceBoard_'+panel).isHidden(),'Restarting the flags clears Echo Cadence on '+panel);
          assert.equal(await id('refrainBoard_'+panel).getAttribute('hidden'), '', 'Restarting the flags hides refrainBoard_'+panel);
          assert(await id('refrainBoard_'+panel).isHidden(),'Restarting the flags clears Cadence Refrain on '+panel);
          assert.equal(await id('pivotBoard_'+panel).getAttribute('hidden'), '', 'Restarting the flags hides pivotBoard_'+panel);
          assert(await id('pivotBoard_'+panel).isHidden(),'Restarting the flags clears Refrain Pivot on '+panel);
          assert.equal(await id('mirrorBoard_'+panel).getAttribute('hidden'), '', 'Restarting the flags hides mirrorBoard_'+panel);
          assert(await id('mirrorBoard_'+panel).isHidden(),'Restarting the flags clears Pivot Mirror on '+panel);
          assert.equal(await id('bloomBoard_'+panel).getAttribute('hidden'), '', 'Restarting the flags hides bloomBoard_'+panel);
          assert(await id('bloomBoard_'+panel).isHidden(),'Restarting the flags clears Mirror Bloom on '+panel);
          assert.equal(await id('spiralBoard_'+panel).getAttribute('hidden'), '', 'Restarting the flags hides spiralBoard_'+panel);
          assert(await id('spiralBoard_'+panel).isHidden(),'Restarting the flags clears Bloom Spiral on '+panel);
          assert.equal(await id('crestBoard_'+panel).getAttribute('hidden'), '', 'Restarting the flags hides crestBoard_'+panel);
          assert(await id('crestBoard_'+panel).isHidden(),'Restarting the flags clears Spiral Crest on '+panel);
          assert.equal(await id('tideBoard_'+panel).getAttribute('hidden'), '', 'Restarting the flags hides tideBoard_'+panel);
          assert(await id('tideBoard_'+panel).isHidden(),'Restarting the flags clears Crest Tide on '+panel);
        }
        assert(await id('hocketBoard_g').isHidden(), 'A fresh flag round closes the composition');
        assert.equal(await id('signalFig_p').locator('[data-phase=current]').getAttribute('data-pulse'),'2');
        assert.deepEqual(await handCursor(),portableBefore,'The handheld reader has its own place');

        await checkTrace(savedOrder,4,1,4);
        await checkPool(2,4,1,'First');
        assert.equal(await id('shuttleFig_g').getAttribute('data-played'),'1');
      }
    }
    await trace('Last','p');
    for (const pick of ['First','First']) {
      await sampler(pick,'g');
      await checkTrace(savedOrder,1,1,3);
      await checkDial(4,1);
    }
    assert.deepEqual(await trace('Last','p'),[]);
    assert.match(await id('traceStatus_p').textContent(),/^Retry 1\./,'First miss after a match starts at one');
    await sampler('Last','p');
    await checkTrace([1,2,3,4],0,1,4);
    assert(await id('rotationBoard_g').isHidden(),'Replacing the saved ribbon locks the dial');
    assert(await printControl.isDisabled());
    await readKeptStitch(4,2);
    assert.deepEqual(await trace('Last','p'),[]);
    assert.match(await id('traceStatus_p').textContent(),/^Retry 1\..*Choose Trace first\.$/,'New ribbon starts a fresh retry count');
    await sampler('First','p');
    await checkTrace([1,2,3,4],0,1,4);
    assert.equal(await id('weaveFig_p').getAttribute('data-played'),'1');
    assert.equal(await id('cfFig_g').getAttribute('data-played'),'1');
    assert.equal(await id('flipFig_g').getAttribute('data-played'),'1');
    for (const lane of ['West','East']) {
      await musicInput('weave',lane,'p');
      assert.equal(await id('shuttleFig_g').getAttribute('data-played'),'1','Partial lap keeps the return position');
      await checkPool(2,4,1,'First');
    }
    await checkReturn(1,savedLanes);
    await checkPool(2,4,1,'First');
    await musicInput('weave','East','p');
    assert.equal(await id('shuttleFig_g').getAttribute('data-played'),'0','A completed take replaces the phrase and rewinds the return');
    assert.equal(await id('shuttleFig_g').locator('[data-next="true"]').getAttribute('data-source-pulse'),'4');
    assert(await id('samplerBoard_g').isHidden(),'New saved phrase locks the sampler');
    assert(await id('traceBoard_p').isHidden(),'New phrase discards the ribbon');
    assert(await id('rotationBoard_p').isHidden());
    for (const step of [0,1,2,3]) {
      await checkReturn(step,['East','West','East','East']);
      assert.equal(await id('samplerFirst_p').isEnabled(),step===3);
    }
    await checkPool(1,4,'','');
    await musicInput('weave','West','p');
    assert.equal(await id('pcFig_g').getAttribute('data-played'),originalCanon);
    await checkScore(2);
    await musicInput('pc','Play','g');
    assert.equal(await id('cfFig_g').getAttribute('data-played'),'1');
    assert.equal(await id('flipFig_g').getAttribute('data-played'),'1','Playing the canon leaves the flip alone');
    assert.equal(await id('weaveFig_g').getAttribute('data-played'),'1','Playing the canon leaves the weave alone');
    await cutoff('East','p');
    assert.equal(await id('flipFig_p').getAttribute('data-played'),'1','Playing the original Take leaves the flip alone');
    await musicInput('flip','Play','p');
    assert.equal(await id('weaveFig_p').getAttribute('data-played'),'1','Replaying either parent leaves the weave alone');
    assert.deepEqual(await cutoff('Lead','p'),[], 'Starting a fresh take is silent');
    assert(await id('flipBoard_g').isHidden());
    assert(await id('weaveBoard_p').isHidden());
    assert(await id('shuttleBoard_g').isHidden());
    assert(await id('samplerBoard_p').isHidden());
    assert(await id('traceBoard_g').isHidden());
    assert.equal(await id('cfFig_g').getAttribute('data-recorded'),'0');
    assert.equal(await id('cfFig_g').getAttribute('data-played'),'0');
    for (const [pulse,voice] of ['Lead','Echo','Lead','Echo'].entries()) {
      const beat = [0,0,2,2][pulse];
      checkChord(await cutoff(voice,'g'),beats[beat].pitches);
    }
    if (!touch) {
      assert.equal(await page.evaluate(()=>document.activeElement.id),'cfEast_g','Completing with Echo focuses Replay in the same panel');
      await page.keyboard.press('Enter');
      checkChord(await tones(),beats[0].pitches);
      assert.equal(await id('cfFig_g').getAttribute('data-played'),'1');
    }
    for (let i=touch?0:1;i<4;i++) await cutoff('East','p');
    for (const [pulse,sourceBeat] of [null,1,1,null].entries()) {
      const sounded=await musicInput('flip','Play','g');
      if (sourceBeat===null) {
        assert.deepEqual(sounded,[],'The flipped voice can be a silent rest');
        assert((await id('flipStatus_p').textContent()).includes('Rest'));
      } else checkChord(sounded,beats[sourceBeat].pitches);
      assert.equal(await id('flipFig_p').getAttribute('data-played'),String(pulse+1));
    }
    await checkScore(2);
    assert.equal(await id('roseStatus_p').textContent(),reader,'Arranging and playing leave the portable reader alone');
    assert.deepEqual(await act('Start','p'),[],'Restart clears the score silently');
    beats.length=0;
    assert(await id('pcBoard_g').isHidden(),'Restarting the trio clears its canon');
    assert(await id('cfBoard_g').isHidden(),'Restarting the trio clears the cutoff take');
    assert(await id('flipBoard_g').isHidden(),'Restarting the trio clears its flip');
    assert(await id('weaveBoard_g').isHidden(),'Restarting the trio clears its weave');
    assert(await id('shuttlePlay_p').isDisabled(),'Restarting disables the return');
    assert(await id('traceFirst_p').isDisabled());
    assert(await id('samplerFirst_p').isDisabled());
    await checkScore();
    await act('Both','g');
  }

  async function exerciseCadence(sequence, path, direction, knownLabels) {
    const move=(name,side)=>musicInput('wc',name,side);
    const marks=[];
    const pitchLabels=[];
    async function checkState() {
      for (const side of ['g','p']) {
        const fig=id('wcFig_'+side);
        assert.equal(await fig.getAttribute('role'),'img');
        assert.equal(await id('wcStatus_'+side).getAttribute('role'),'status');
        assert.equal(await fig.getAttribute('data-direction'),direction);
        assert.equal(await fig.getAttribute('data-solved'),String(marks.length));
        const edges=await fig.locator('[data-cadence-edge]').evaluateAll(nodes=>nodes.map(n=>[
          Number(n.dataset.from),Number(n.dataset.to),n.dataset.mark,n.dataset.phase
        ]));
        assert.deepEqual(edges,path.slice(1).map((to,i)=>[path[i],to,marks[i]||'',
          i<marks.length?'earned':i===marks.length?'current':'waiting']));
      }
      assert.equal(await id('wcFig_p').getAttribute('aria-label'),await id('wcFig_g').getAttribute('aria-label'));
      assert.equal(await id('wcStatus_p').textContent(),await id('wcStatus_g').textContent());
    }
    assert.deepEqual(await move('Start','p'),[]);
    const opening=await id('wcStatus_p').textContent();
    assert.match(opening,/Edge 1(?:\s*\/\s*| of )3/i);
    assert.match(opening,new RegExp('Petals? '+path[0]+' (?:→|to) '+path[1],'i'));
    assert(await id('wtBoard_g').isHidden(),'Starting a cadence clears the previous arrangement');
    const stored=await savedRosette();
    for (let i=0;i<3;i++) {
      await checkState();
      const fig=id('wcFig_p');
      assert.equal(await fig.getAttribute('data-from'),String(path[i]));
      assert.equal(await fig.getAttribute('data-to'),String(path[i+1]));
      const labels=[];
      const heard=[false,false];
      assert(await id('wcHarmony_g').isDisabled());
      for (const k of (i%2 ? [0,1] : [1,0])) {
        const voice=k?'arrival':'departure', petal=path[i+k]-1;
        const recorded=await move(k?'Arrival':'Departure',k?'p':'g');
        assert.deepEqual(frequencies(recorded),sequence[petal].pitches,'Audition sounds only the original petal');
        if (!touch) assert.equal(new Set(recorded.map(n=>n.time)).size,1);
        heard[k]=true;
        const caption=fig.locator('[data-cadence-voice="'+voice+'"]');
        labels[k]=await caption.getAttribute('data-pitches');
        assert.match(labels[k],/^(Kite|Half Moon|Ember Peaks)( \+ (Kite|Half Moon|Ember Peaks))*$/);
        assert((await caption.textContent()).includes(labels[k]),'Muted listeners see the actual pitches on the card');
        assert((await fig.getAttribute('aria-label')).includes(labels[k]));
        if (knownLabels) assert.equal(labels[k],knownLabels[petal]);
        pitchLabels[petal]=labels[k];
        if (i===0 && !heard.every(Boolean)) {
          const replay=await move(k?'Arrival':'Departure','g');
          assert.deepEqual(frequencies(replay),sequence[petal].pitches);
          assert(await id('wcEcho_p').isDisabled(),'Repeating one voice cannot substitute for the other');
        }
        for (const side of ['g','p']) {
          for (const name of ['Echo','Harmony']) assert.equal(await id('wc'+name+'_'+side).isEnabled(),heard.every(Boolean));
          assert.deepEqual(await id('wcFig_'+side).locator('[data-cadence-voice]').evaluateAll(nodes=>nodes.map(n=>n.dataset.heard)),heard.map(String));
        }
      }
      const same=labels[0]===labels[1];
      const a=sequence[path[i]-1].pitches,b=sequence[path[i+1]-1].pitches;
      if (!touch) assert.equal(same,JSON.stringify(a)===JSON.stringify(b),'Audible pitch-set equality matches the displayed voices');
      if (i===0) {
        assert.deepEqual(await move(same?'Harmony':'Echo','p'),[],'A wrong guess is silent');
        assert.match(await id('wcStatus_g').textContent(),/Try again/i);
        await checkState();
        assert(await id('wcHarmony_p').isEnabled());
      }
      assert(await id('wtBoard_p').isHidden(),'An unfinished cadence cannot be arranged');
      const answer=same?'Echo':'Harmony';
      const sounded=await move(answer,'g');
      assert.deepEqual(frequencies(sounded),[...new Set([...a,...b])].sort((x,y)=>x-y),'Success plays each distinct original pitch once');
      if (!touch) assert.equal(new Set(sounded.map(n=>n.time)).size,1);
      marks.push(answer);
    }
    await checkState();
    assert.match(await id('wcStatus_p').textContent(),/Cadence complete/i);
    assert(await id('wcEcho_g').isDisabled());
    assert(await id('wcDeparture_p').isDisabled());
    assert.doesNotMatch(await id('wcFig_p').getAttribute('aria-label'),/\.\s*\./,'Completed score has no empty sentence');
    assert(await id('wtStart_p').isEnabled());
    // The fixture's first edge is a unison across different panels; its last edge overlaps.
    // Both normal laps arrive at Half Moon on edge 2. Edge 3 adds Ember Peaks,
    // so the repeated Outer pair can distinguish the partner from the lead.
    const choices=knownLabels?['Both','Departure','Both']:['Departure','Arrival','Both'];
    await exerciseTrio(sequence,pitchLabels,path,direction,choices);
    assert.deepEqual(await savedRosette(),stored,'Both performances leave the stored rosette intact');
    if (knownLabels) {
      assert.deepEqual(await move('Start','p'),[]);
      assert(await id('wtBoard_p').isHidden(),'Replaying the cadence clears a partial arrangement');
      assert.equal(await id('wcFig_g').getAttribute('data-solved'),'0');
      assert(await id('wcHarmony_p').isDisabled());
    }
  }

  async function exercisePitchFixture() {
    // Two different printed panels sound Ember. A third shares Ember and also sounds Half Moon.
    const fixture={ver:1,playbill:{ver:1}};
    fixture.pins=[3,2,1];
    fixture.playbill.callers=['Lead','Lead','Lead'];
    fixture.playbill.folio={
      ver:1,refrain:1,pairs:{Meet:[3,3],Cross:[2,1],Return:[0,1]},
      fold:{ver:1,light:'Dusk',tiles:[1,0,0,2],strip:{ver:1,pins:[1,5,7],
        swatch:{ver:1,flower:'Tide',mark:{ver:1,bearing:1,score:{ver:1,chart:'ember',col:0,role:'harp',note:'moon'}}}}}
    };
    await page.evaluate(({key,fixture,touch})=>localStorage.setItem(key,JSON.stringify({rosette:fixture,sound:!touch})),{key,fixture,touch});
    await page.reload();
    const fixturePanels=await id('roseFig_p').locator('[data-petal]').evaluateAll(nodes=>nodes.map(n=>Number(n.dataset.panel)));
    assert.deepEqual(fixturePanels,[3,2,4],'Distinct printed panels can have the same chord');
    const fixturePetals=[];
    for (let i=0;i<3;i++) fixturePetals.push({pitches:frequencies(await musicInput('rose','Play','p'))});
    if (!touch) {
      const [a,b,c]=fixturePetals.map(p=>p.pitches);
      assert.deepEqual(a,b);
      assert.equal(a.length,4,'One harp pitch sounds four partials');
      assert.equal(c.length,8,'The two-pitch chord sounds eight partials');
      assert(a.every(hz=>c.includes(hz)));
    }
    for (const name of ['Start','East','East','East']) await musicInput('round',name,'p');
    await exerciseCadence(fixturePetals,[1,2,3,1],'clockwise',['Ember Peaks','Ember Peaks','Half Moon + Ember Peaks']);
  }

  if (flipOnly) {
    await exercisePitchFixture();
    assert.deepEqual(errors,[]);
    return;
  }

  async function exerciseRound(sequence) {
    const portable=await id('roseStatus_p').textContent();
    assert.deepEqual(await musicInput('round','Start','p'),[],'Starting a round is silent');
    await checkRound(sequence,[1],'');
    await roundStep(sequence,[1,2],'clockwise','p');
    assert(await id('wcBoard_p').isHidden(),'A partial lap cannot unlock cadence');
    await roundStep(sequence,[1,2,3],'clockwise','g');
    // Reversing abandons the two clockwise arcs and starts counting from petal 3.
    await roundStep(sequence,[3,2],'counterclockwise','p');
    await roundStep(sequence,[3,2,1],'counterclockwise','g');
    await roundStep(sequence,[3,2,1,3],'counterclockwise','p');
    await exerciseCadence(sequence,[3,2,1,3],'counterclockwise');
    await roundStep(sequence,[3,2],'counterclockwise','g');
    assert(await id('wtBoard_p').isHidden(),'A new lap dismisses a partial arrangement');
    assert(await id('wcBoard_g').isHidden(),'A further round step dismisses the completed lap and its cadence');
    // Start a clockwise lap from petal 2; closing the figure need not land on petal 1.
    await roundStep(sequence,[2,3],'clockwise','p');
    await roundStep(sequence,[2,3,1],'clockwise','g');
    await roundStep(sequence,[2,3,1,2],'clockwise','p');
    await exerciseCadence(sequence,[2,3,1,2],'clockwise');
    assert.equal(await id('roseStatus_p').textContent(),portable,'Round movement preserves the portable reader');
    await playPetal(sequence,1,'g');
    await checkRound(sequence,[2,3,1,2],'clockwise');
    assert.deepEqual(await musicInput('round','Start','g'),[],'Reset clears the wreath silently');
    await checkRound(sequence,[1],'');
    assert(await id('wtBoard_p').isHidden(),'Resetting the round dismisses the score');
    assert(await id('wcBoard_g').isHidden(),'Resetting the round clears cadence');
    assert.deepEqual(await musicInput('rose','Rewind','p'),[]);
    await playPetal(sequence,0,'p');
  }

  let checkedRound = false;
  async function keepRosette(pins) {
    const previous=await savedRosette();
    const print=await savedPlaybill();
    const reader=await id('pbStatus_p').textContent();
    const forward=await id('medleyStatus_p').textContent();
    const encore=await id('encoreStatus_p').textContent();
    assert.equal(await id('roseKeep_p').textContent(),previous?'Replace rosette':'Keep rosette');
    if (previous) {
      await tap(page.getByRole('tab',{name:'Guide',exact:true}));
      assert.deepEqual(await musicInput('round','Start','g'),[]);
      await roundStep(rosetteSequence,[1,2],'clockwise','g');
      await roundStep(rosetteSequence,[1,2,3],'clockwise','g');
      await roundStep(rosetteSequence,[1,2,3,1],'clockwise','g');
      await musicInput('wc','Start','g');
      for (let edge=0;edge<3;edge++) {
        await musicInput('wc','Arrival','g');
        await musicInput('wc','Departure','g');
        const pair=await id('wcFig_g').locator('[data-cadence-voice]').evaluateAll(voices=>voices.map(v=>v.dataset.pitches));
        await musicInput('wc',pair[0]===pair[1]?'Echo':'Harmony','g');
      }
      await musicInput('wt','Start','g');
      await musicInput('wt','Arrival','g');
      const oldTrio=await id('wtFig_g').getAttribute('aria-label');
      const oldCadence=await id('wcFig_g').getAttribute('aria-label');
      const oldDrawing=await id('roseFig_g').getAttribute('aria-label');
      await page.evaluate(()=>{
        const original=Storage.prototype.setItem;
        Storage.prototype.setItem=function() {
          Storage.prototype.setItem=original;
          throw new DOMException('Full storage','QuotaExceededError');
        };
      });
      await tap(id('roseKeep_g'));
      assert.deepEqual(await tones(),[]);
      assert.match(await id('roseStatus_g').textContent(),/could not save/i);
      assert.deepEqual(await savedRosette(),previous);
      await checkRound(rosetteSequence,[1,2,3,1],'clockwise');
      assert.equal(await id('wcFig_g').getAttribute('aria-label'),oldCadence);
      assert.equal(await id('wtFig_g').getAttribute('aria-label'),oldTrio,'A failed replacement preserves the score');
      assert.equal(await id('roseFig_g').getAttribute('aria-label'),oldDrawing);
      assert(await id('roseKeep_p').isEnabled(),'The failed save preserves the claim');
    }
    assert.deepEqual(await musicInput('rose','Keep','p'),[]);
    const snapshot=await savedRosette();
    assert.deepEqual(snapshot.playbill,print);
    assert.deepEqual(snapshot.pins,pins.map(n=>n.stamp),'Save forward pin order including repeated stamps');
    assert.equal(snapshot.ver,1);
    rosetteSequence=pins.slice().reverse();
    for (const side of ['g','p']) {
      assert.equal(await id('roundBoard_'+side).getAttribute('hidden'),null);
      assert(await id('roundStart_'+side).isEnabled());
      assert(await id('wtBoard_'+side).isHidden(),'Replacing the rosette clears the arrangement');
      assert(await id('wcBoard_'+side).isHidden(),'Replacing the stored rosette clears cadence');
      assert(await id('roundEast_'+side).isDisabled(),'A claimed replacement needs a new seating');
      assert(await id('roundWest_'+side).isDisabled());
    }
    assert(await id('roseKeep_p').isDisabled());
    assert(await id('roseKeep_g').isDisabled(),'The completion earns a single claim across both panels');
    await checkPetals(rosetteSequence,-1);
    for (const i of [0,1,2,0]) await playPetal(rosetteSequence,i,i===1?'g':'p');
    assert.deepEqual(await musicInput('rose','Rewind','g'),[]);
    await checkPetals(rosetteSequence,-1);
    await playPetal(rosetteSequence,0,'p');
    if (!checkedRound) {
      await exerciseRound(rosetteSequence);
      checkedRound=true;
    }
    assert.equal(await id('pbStatus_p').textContent(),reader);
    assert.equal(await id('medleyStatus_p').textContent(),forward);
    assert.equal(await id('encoreStatus_p').textContent(),encore);
    assert.deepEqual(await savedRosette(),snapshot);
  }

  async function exerciseEncore(pins) {
    assert.deepEqual(await musicInput('encore','Start','g'),[]);
    await checkEncore(pins,0);
    // The browsed third stamp differs from the second stamp pinned in slot three.
    assert(await id('roseKeep_p').isDisabled(),'Starting the encore cannot earn a rosette');
    assert.deepEqual(await musicInput('encore','Submit','p'),[],'An incorrect stamp is silent');
    assert.match(await id('encoreStatus_p').textContent(),/try again/i);
    await checkEncore(pins,0);
    await musicInput('marquee','Prev','g'); // Select stamp two, the last pin.
    for (const [step,slot] of [2,1,0].entries()) {
      if (step===1) await musicInput('marquee','Prev','p'); // Slots two and one both hold stamp one.
      const heard=await musicInput('encore','Submit',step===1?'g':'p');
      assert.deepEqual(frequencies(heard),pins[slot].pitches,'Reverse encore plays the original pinned chord');
      if (!touch) assert.equal(new Set(heard.map(n=>n.time)).size,1);
      await checkEncore(pins,step+1);
      if (step===0) {
        const forward=await musicInput('medley','Play','g');
        assert.deepEqual(frequencies(forward),pins[1].pitches,'Regular playback keeps its forward position');
        await checkEncore(pins,1);
      }
    }
    await checkMedley(pins,1);
    await keepRosette(pins);
    assert.deepEqual(await musicInput('encore','Start','g'),[]);
    await checkPetals(rosetteSequence,0);
    assert(await id('roseKeep_p').isDisabled());
    await checkEncore(pins,0);
    await checkMedley(pins,1);
  }

  async function exerciseMedley(sequence,cues) {
    // Both Marquee routes above finish at the first stamp. Build a 1–1–2 setlist, then browse to 3.
    const pins=[];
    await checkMedley(pins);
    for (const [i,index] of [0,0,1].entries()) {
      if (i===2) await musicInput('marquee','Next','p');
      assert.deepEqual(await musicInput('medley','Pin',i===1?'g':'p'),[],'Pinning a stamp is silent');
      pins.push(cues[index]);
      await checkMedley(pins);
    }
    await musicInput('marquee','Next','g');
    await checkMedley(pins);
    assert(await id('encoreStart_p').isDisabled(),'Pinning three stamps alone cannot unlock encore');
    for (const index of [0,1,2,0]) {
      const notes=await musicInput('medley','Play',index===1?'g':'p');
      assert.deepEqual(frequencies(notes),pins[index].pitches,'Medley sounds the chord from the pinned print');
      if (!touch) assert.equal(new Set(notes.map(n=>n.time)).size,1,'All chord pitches share one onset');
      await checkMedley(pins,index);
      await checkSpotlight(sequence,3,2);
      if (index===1) assert(await id('encoreStart_g').isDisabled(),'Two played slots cannot unlock encore');
    }
    await exerciseEncore(pins);
  }

  async function exerciseSpotlight(sequence) {
    const cues=[sequence[1],sequence[2],sequence[5]];
    const reader=await id('pbStatus_g').textContent();
    const copy=await savedPlaybill();
    await checkSpotlight(sequence,-1);
    assert.deepEqual(await musicInput('spot','Start','p'),[]);
    for (const [i,note] of cues.entries()) {
      await checkSpotlight(sequence,i);
      const side=i===1?'g':'p';
      const other=side==='g'?'p':'g';
      const miss=note.voice==='Lead'?'Answer':'Lead';
      assert.deepEqual(await musicInput('spot',miss,side),[],'A missed spotlight stays silent');
      assert.match(await id('spotStatus_'+side).textContent(),/try again/i);
      await checkSpotlight(sequence,i);
      assert.deepEqual(await musicInput('spot','Start',other),[],'Checking the cue must preserve the lit lamps');
      await checkSpotlight(sequence,i);
      const sounds=await musicInput('spot',note.voice,side);
      assert.deepEqual(frequencies(sounds),note.pitches,'A correct spotlight plays its original printed panel');
      if (!touch) assert.equal(new Set(sounds.map(n=>n.time)).size,1,'The spotlight chord sounds at one onset');
    }
    await checkSpotlight(sequence,3);
    // Reverse-first also runs on muted touch, where the lamp frame and text are the playable cues.
    const steps=touch ? [['Prev',2],['Next',0],['Next',1],['Prev',0]] :
      [['Next',0],['Prev',2],['Prev',1],['Next',2],['Next',0]];
    for (const [step,[action,index]] of steps.entries()) {
      const sounds=await musicInput('marquee',action,step%2?'g':'p');
      assert.deepEqual(frequencies(sounds),cues[index].pitches,'A marquee step sounds the original printed chord');
      if (!touch) assert.equal(new Set(sounds.map(n=>n.time)).size,1,'Chord pitches share a single onset');
      await checkSpotlight(sequence,3,index);
      assert.equal(await id('pbStatus_g').textContent(),reader,'Marquee leaves the six-panel reader parked');
    }
    await exerciseMedley(sequence,cues);
    assert.equal(await id('pbStatus_p').textContent(),reader,'Spotlight and medley leave the playbill reader parked');
    assert.deepEqual(await savedPlaybill(),copy);
    assert.deepEqual(await musicInput('spot','Start','g'),[],'After three lamps a check starts a new performance');
    await checkSpotlight(sequence,0);
  }

  async function keepAfterRewind(performance) {
    const side='p';
    const previous=await savedPlaybill();
    const oldRewind=await id('rwStatus_'+side).textContent();
    assert.equal(await id('pbKeep_'+side).textContent(),keptSequence?'Replace playbill':'Keep playbill');
    if (keptSequence) {
      assert.deepEqual(previous,keptSnapshot,'Finishing a new arrangement leaves the earlier print intact');
      assert.deepEqual(await musicInput('spot','Start',side),[]);
      assert(await id('spotLead_'+side).isEnabled(),'The previous print owns an active spotlight');
      const previousCues=[keptSequence[1],keptSequence[2],keptSequence[5]];
      for (const note of previousCues) await musicInput('spot',note.voice,side);
      await musicInput('marquee','Prev',side);
      await checkSpotlight(keptSequence,3,2);
      const oldPins=Array(3).fill(previousCues[2]);
      for (const pin of oldPins) assert.deepEqual(await musicInput('medley','Pin',side),[]);
      for (const pin of oldPins) assert.deepEqual(frequencies(await musicInput('medley','Play',side)),pin.pitches);
      await checkMedley(oldPins,2);
      await musicInput('encore','Start',side);
      assert.deepEqual(frequencies(await musicInput('encore','Submit',side)),oldPins[2].pitches);
      await checkEncore(oldPins,1);
      const previousLamps=await id('spotFig_'+side).getAttribute('aria-label');
      // Tab navigation also saves preferences. Install the failure on the keep action itself.
      await tap(page.getByRole('tab',{name:'Postcard Pairs',exact:true}));
      await page.evaluate(()=>{
        const save=Storage.prototype.setItem;
        Storage.prototype.setItem=function() {
          Storage.prototype.setItem=save;
          throw new DOMException('Full storage','QuotaExceededError');
        };
      });
      await tap(id('pbKeep_'+side));
      assert.deepEqual(await tones(),[]);
      assert.match(await id('pbStatus_'+side).textContent(),/could not save/i);
      assert.deepEqual(await savedPlaybill(),previous);
      assert.equal(await id('spotFig_'+side).getAttribute('aria-label'),previousLamps);
      await checkSpotlight(keptSequence,3,2);
      await checkMedley(oldPins,2);
      await checkEncore(oldPins,1);
      assert(await id('marqueeNext_'+side).isEnabled(),'A failed replacement preserves the earned marquee');
      assert(await id('pbKeep_'+side).isEnabled());
    }
    assert.deepEqual(await musicInput('pb','Keep',side),[]);
    assert(await id('encoreStart_p').isDisabled(),'Saving a replacement print clears its predecessor’s earned encore');
    const saved=await savedPlaybill();
    assert.deepEqual(saved.folio,await savedFolio());
    assert.deepEqual(saved.callers,performance.filter(note=>note.part==='Call').map(note=>note.voice));
    for (const panel of ['g','p']) assert(await id('pbKeep_'+panel).isDisabled(),'One print per arrangement');
    keptSnapshot=saved;
    keptSequence=[...performance].reverse();
    await checkPlaybillReader(keptSequence,0);
    for (let i=0;i<keptSequence.length;i++) await playPrintedNote(keptSequence,i,i%2?'p':'g');
    await playPrintedNote(keptSequence,0,'g');
    await exerciseSpotlight(keptSequence);
    assert.deepEqual(await musicInput('pb','Reset','p'),[],'Quiet rewinding issues no notes');
    await checkPlaybillReader(keptSequence,0);
    await checkSpotlight(keptSequence,0);
    assert.equal(await id('rwStatus_'+side).textContent(),oldRewind,'Reading the print leaves desk progress alone');
    assert.deepEqual(await savedPlaybill(),saved);
  }

  async function checkRewindLocked() {
    for (const side of ['g','p']) {
      assert(await id('rwBoard_'+side).isHidden(),'Rewind needs three completed Curtain Call exchanges');
      assert(await id('rwPlay_'+side).isDisabled());
      assert.equal(await id('rwFig_'+side).locator('[data-rewind-beat]').count(),0);
    }
  }

  async function checkRewind(performance, played) {
    const sequence = [...performance].reverse();
    const cues = sequence.map(note=>'Stamp '+note.stamp+' · '+note.voice+' '+note.part.toLowerCase()+' · panel '+note.panel);
    for (const side of ['g','p']) {
      assert.equal(await id('rwBoard_'+side).getAttribute('hidden'),null);
      assert.equal(await id('rwPlay_'+side).textContent(),'Play rewind note');
      assert(await id('rwPlay_'+side).isEnabled());
      const fig=id('rwFig_'+side);
      const live=id('rwStatus_'+side);
      assert.equal(await fig.getAttribute('role'),'img');
      assert.equal(await live.getAttribute('role'),'status');
      const cells=await fig.locator('[data-rewind-beat]').evaluateAll(nodes=>nodes.map(n=>[
        Number(n.dataset.rewindBeat), Number(n.dataset.stamp), n.dataset.voice, n.dataset.part,
        Number(n.dataset.panel), n.dataset.phase
      ]));
      assert.deepEqual(cells,sequence.map((note,i)=>[i+1,note.stamp,note.voice,note.part,note.panel,
        i<played?'played':i===played?'next':'waiting']),'The six rewind beats follow the performed panels backwards');
      const label=await fig.getAttribute('aria-label');
      for (const [i,cue] of cues.entries()) {
        const phase=i<played?'Played':i===played?'Next':'Waiting';
        assert(label.includes('Beat '+(i+1)+'. '+cue+'. '+phase+'.'),label);
      }
      const status=await live.textContent();
      if (played) {
        assert(status.toLowerCase().includes('played beat '+played+'/6'),status);
        assert(status.includes(cues[played-1]),status);
      }
      if (played<sequence.length) {
        assert(status.toLowerCase().includes('next: beat '+(played+1)+'/6'),status);
        assert(status.includes(cues[played]),status);
      } else {
        assert.match(status,/rewind complete/i);
      }
    }
    assert.equal(await id('rwStatus_g').textContent(),await id('rwStatus_p').textContent());
    assert.equal(await id('rwFig_g').getAttribute('aria-label'),await id('rwFig_p').getAttribute('aria-label'));
  }

  async function exerciseAllRewindArrangements(order) {
    // A completed inversion supports repeated arrangements without replaying the earlier games.
    await tap(page.getByRole('tab',{name:'Postcard Pairs',exact:true}));
    const roles=['Lead','Answer'];
    for (const first of roles) for (const second of roles) for (const third of roles) {
      const forward=[];
      for (const [i,voice] of [first,second,third].entries()) {
        const pair=completedDial[order[2-i]];
        const leadCalls=voice==='Lead';
        for (const [part,actor,panel] of [['Call',voice,pair[leadCalls?0:1]],
          ['Reply',leadCalls?'Answer':'Lead',pair[leadCalls?1:0]]]) {
          await id('cc'+(part==='Call'?voice:'Reply')+'_p').press('Enter');
          forward.push({stamp:3-i,voice:actor,part,panel:panel+1,pitches:frequencies(await tones())});
        }
      }
      await checkRewind(forward,0);
      for (const note of [...forward].reverse()) {
        await id('rwPlay_p').press('Enter');
        assert.deepEqual(frequencies(await tones()),note.pitches,[first,second,third].join(' → '));
      }
      await checkRewind(forward,6);
    }
  }

  async function exerciseRewind(performance,parked) {
    const reversed=[...performance].reverse();
    await checkRewind(performance,0);
    assert(await id('pbKeep_p').isDisabled());
    for (let i=0;i<=reversed.length;i++) {
      const index=i%reversed.length;
      const side=i%2?'g':'p';
      const notes=await musicInput('rw','Play',side);
      assert.deepEqual(frequencies(notes),reversed[index].pitches,'Rewind reproduces only the recorded panel at beat '+(index+1));
      if (!touch) assert.equal(new Set(notes.map(n=>n.time)).size,1,'All pitches on a panel share their onset');
      await checkRewind(performance,index+1);
      for (const panel of ['g','p']) assert.equal(await id('pbKeep_'+panel).isEnabled(),i>=5,
        'Only a full rewind earns the print; the seventh tap retains it');
      if (i===2) {
        await tap(id('folioPlay_'+side));
        await tones();
        const advanced=await id('folioStatus_'+side).textContent();
        assert.notEqual(advanced,parked);
        parked=advanced;
        await checkRewind(performance,index+1);
      }
      assert.equal(await id('folioStatus_'+side).textContent(),parked);
    }
    return parked;
  }

  async function checkCurtainLocked() {
    await checkRewindLocked();
    for (const side of ['g','p']) {
      assert(await id('ccBoard_'+side).isHidden(),'Curtain Call unlocks after the third inversion reply');
      for (const action of ['Lead','Answer','Reply']) assert(await id('cc'+action+'_'+side).isDisabled());
      assert.equal(await id('ccFig_'+side).locator('[data-curtain-stamp]').count(),0);
    }
  }

  async function checkCurtain(order,history,pending=null) {
    if (history.length<3) await checkRewindLocked();
    for (const side of ['p','g']) {
      const board=id('ccBoard_'+side);
      assert.equal(await board.getAttribute('hidden'),null);
      for (const [action,text] of [['Lead','Lead calls'],['Answer','Answer calls'],['Reply','Play reply']]) {
        const button=id('cc'+action+'_'+side);
        assert.equal(await button.textContent(),text);
        assert.equal(await button.isEnabled(),action==='Reply'?Boolean(pending):!pending);
      }
      const fig=id('ccFig_'+side);
      assert.equal(await fig.getAttribute('role'),'img');
      assert.equal(await id('ccStatus_'+side).getAttribute('role'),'status');
      const cells=await fig.locator('[data-curtain-stamp]').evaluateAll(nodes=>nodes.map(n=>({
        stamp:Number(n.dataset.curtainStamp),phase:n.dataset.phase,caller:n.dataset.caller||null,
        lead:Number(n.dataset.lead),answer:Number(n.dataset.answer)
      })));
      assert.deepEqual(cells.map(c=>c.stamp),[3,2,1]);
      const label=await fig.getAttribute('aria-label');
      for (const [i,cell] of cells.entries()) {
        const called=i===history.length && pending!==null;
        assert.equal(cell.phase,i<history.length?'answered':called?'called':'waiting');
        const caller=history[i] || (called?pending:null);
        assert.equal(cell.caller,caller,'Each earned caller stays on its stamp');
        if (!caller) continue;
        const [lead,answer]=completedDial[order[2-i]];
        assert.deepEqual([cell.lead,cell.answer],[lead+1,answer+1],'Both original panel numbers stay readable');
        const [from,to,reply]=caller==='Lead'?[lead,answer,'Answer']:[answer,lead,'Lead'];
        const cue='Stamp '+(3-i)+'. '+caller+' calls on panel '+(from+1)+'. '+reply+' replies on panel '+(to+1)+'.';
        assert(label.includes(cue),label);
        const status=await id('ccStatus_'+side).textContent();
        if (called) {
          assert(status.includes('Stamp '+(3-i)+'. '+caller+' calls on panel '+(from+1)),status);
          assert(status.includes(reply.toLowerCase()+' reply on panel '+(to+1)),status);
        } else if (history.length===3) {
          assert(status.includes(history.join(' → ')),status);
        }
      }
    }
    assert.equal(await id('ccStatus_g').textContent(),await id('ccStatus_p').textContent());
  }

  async function exerciseCurtain(order,swing,expected,parked) {
    const performance=[];
    const arrangement=touch?['Answer','Answer','Lead']:['Lead','Answer','Answer'];
    const history=[];
    const saved=await savedFolio();
    await checkCurtain(order,history);
    for (const [i,caller] of arrangement.entries()) {
      const side=i===1?'g':'p';
      const other=side==='g'?'p':'g';
      const [lead,answer]=completedDial[order[2-i]];
      const [from,to]=caller==='Lead'?[lead,answer]:[answer,lead];
      await id('ccReply_'+side).evaluate(button=>button.click());
      assert.deepEqual(await tones(),[],'A premature reply stays silent');
      await checkCurtain(order,history);
      const call=await curtainInput(caller,side);
      assert.deepEqual(frequencies(call),expected(swing[from]),'The chosen caller plays its entire original panel alone');
      if (!touch) assert.equal(new Set(call.map(n=>n.time)).size,1);
      await checkCurtain(order,history,caller);
      for (const attempted of ['Lead','Answer']) {
        await id('cc'+attempted+'_'+other).evaluate(button=>button.click());
        assert.deepEqual(await tones(),[],'Pending caller choices cannot be replaced or retriggered');
      }
      await checkCurtain(order,history,caller);
      if (i===1) {
        await tap(id('folioPlay_'+side));
        await tones();
        const advanced=await id('folioStatus_'+side).textContent();
        assert.notEqual(advanced,parked);
        parked=advanced;
        await checkCurtain(order,history,caller);
      }
      const reply=await curtainInput('Reply',other);
      assert.deepEqual(frequencies(reply),expected(swing[to]),'Only the other original panel plays on reply');
      if (!touch) assert.equal(new Set(reply.map(n=>n.time)).size,1);
      performance.push({stamp:3-i, voice:caller, part:'Call', panel:from+1, pitches:frequencies(call)},
        {stamp:3-i, voice:caller==='Lead'?'Answer':'Lead', part:'Reply', panel:to+1, pitches:frequencies(reply)});
      history.push(caller);
      await checkCurtain(order,history);
      assert.equal(await id('folioStatus_'+other).textContent(),parked);
    }
    parked=await exerciseRewind(performance,parked);
    await keepAfterRewind(performance);
    await checkCurtain(order,history);
    if (!touch && !checkedArrangements) {
      await exerciseAllRewindArrangements(order);
      checkedArrangements=true;
    }
    assert.deepEqual(await savedFolio(),saved);
    const fresh=arrangement[0]==='Lead'?'Answer':'Lead';
    const pair=completedDial[order[2]];
    assert.deepEqual(frequencies(await curtainInput(fresh,'g')),expected(swing[pair[fresh==='Lead'?0:1]]));
    await checkCurtain(order,[],fresh);
    await checkSpotlight(keptSequence,0);
    assert(await id('pbKeep_g').isDisabled());
    await playPrintedNote(keptSequence,0,'g');
    return parked;
  }

  async function checkInversionLocked() {
    await checkCurtainLocked();
    for (const side of ['p','g']) {
      assert(await id('diBoard_'+side).isHidden(),'Inversion requires a completed forward duet');
      for (const action of ['Call',...directions]) assert(await id('di'+action+'_'+side).isDisabled());
      assert.equal(await id('diFig_'+side).locator('[data-inversion-stamp]').count(),0);
    }
  }

  async function checkDuetLocked() {
    await checkInversionLocked();
    for (const side of ['p','g']) {
      assert(await id('rdBoard_'+side).isHidden());
      for (const action of ['Call','Reset',...directions]) assert(await id('rd'+action+'_'+side).isDisabled());
      assert.equal(await id('rdFig_'+side).locator('[data-duet-stamp]').count(),0);
    }
  }

  async function checkDuetStamps(order, answered, called, inverted = false) {
    if (!inverted && answered < 3) await checkInversionLocked();
    if (inverted && answered < 3) await checkCurtainLocked();
    const prefix = inverted ? 'di' : 'rd';
    const stampKey = inverted ? 'inversionStamp' : 'duetStamp';
    const stampSelector = inverted ? '[data-inversion-stamp]' : '[data-duet-stamp]';
    const expected=[...order].reverse().map((motion,i)=>{
      const phase=i<answered?'answered':i===answered && called?'called':'waiting';
      const [lead,answer]=completedDial[motion];
      return [String(3-i),phase,String(i===answered),
        phase==='waiting'?null:String(lead+1),phase==='waiting'?null:String(answer+1)];
    });
    for (const side of ['p','g']) {
      const board = id(prefix+'Board_'+side);
      assert.equal(await board.getAttribute('hidden'),null);
      const fig=id(prefix+'Fig_'+side);
      const states=await fig.locator(stampSelector).evaluateAll((nodes,key)=>nodes.map(n=>
        [n.dataset[key],n.dataset.phase,n.dataset.current,n.dataset.lead ?? null,n.dataset.answer ?? null]),stampKey);
      assert.deepEqual(states,expected,'The two voices belong to their original numbered stamp');
      assert(await id(prefix+'Call_'+side).isEnabled());
      for (const dir of directions) {
        assert.equal(await id(prefix+dir+'_'+side).isEnabled(),called);
        if (inverted) assert.equal(await board.getByRole('button',{name:dir+' lead number',exact:true,includeHidden:true}).count(),1);
      }
      assert.equal(await fig.getAttribute('role'),'img');
      const label=await fig.getAttribute('aria-label');
      if (inverted) assert.match(label,/Answer calls.*Lead replies/i);
      for (const [,phase,,lead,answer] of expected) {
        if (phase!=='waiting') {
          const cues = inverted ? ['Answer panel '+answer, 'Lead panel '+lead] : ['Call panel '+lead, 'Answer panel '+answer];
          assert(cues.every(cue=>label.includes(cue)),label);
        }
      }
      assert.equal(await id(prefix+'Status_'+side).getAttribute('role'),'status');
    }
    assert.equal(await id(prefix+'Status_g').textContent(),await id(prefix+'Status_p').textContent());
  }

  async function exerciseInversion(order,swing,expected,parked) {
    for (const [beat,motion] of [...order].reverse().entries()) {
      const side=beat===1?'g':'p';
      const [lead,answer]=completedDial[motion];
      const relation=directions[Math.sign(lead-answer)+1];
      await checkDuetStamps(order,beat,false,true);
      await id('di'+relation+'_'+side).evaluate(button=>button.click());
      assert.deepEqual(await tones(),[],'The lead cannot reply until the desk plays the answer');
      await checkDuetStamps(order,beat,false,true);
      for (let play=0;play<2;play++) {
        const sounded=await inversionInput('Call',side);
        assert.deepEqual(frequencies(sounded),expected(swing[answer]),'The original answer panel calls alone');
        if (!touch) assert.equal(new Set(sounded.map(n=>n.time)).size,1,'All tones of the calling panel share an onset');
        await checkDuetStamps(order,beat,true,true);
      }
      const cue=await id('diStatus_'+side).textContent();
      assert(cue.includes('Answer panel '+(answer+1)) && cue.includes('lead panel '+(lead+1)),cue);
      assert(cue.indexOf('Answer panel')<cue.indexOf('lead panel'),cue);
      const wrong=directions[(directions.indexOf(relation)+1)%directions.length];
      assert.deepEqual(await inversionInput(wrong,side),[],'An incorrect lead number must hold the call silently');
      assert.match(await id('diStatus_'+side).textContent(),/Try again/i);
      await checkDuetStamps(order,beat,true,true);
      if (beat===1) {
        await tap(id('folioPlay_'+side));
        await tones();
        const advanced=await id('folioStatus_'+side).textContent();
        assert.notEqual(advanced,parked);
        parked=advanced;
        await checkDuetStamps(order,beat,true,true);
      }
      const sounded=await inversionInput(relation,side);
      assert.deepEqual(frequencies(sounded),expected(swing[lead]),'The reply sounds only the original lead panel');
      if (!touch) assert.equal(new Set(sounded.map(n=>n.time)).size,1,'All reply tones share an onset');
      const result=await id('diStatus_'+side).textContent();
      assert(result.includes('lead panel '+(lead+1)) && result.includes(relation),result);
      assert.equal(await id('folioStatus_'+side).textContent(),parked);
      await checkDuetStamps(order,beat+1,false,true);
      await checkDuetStamps(order,3,false);
    }
    assert.match(await id('diStatus_p').textContent(),/Inversion complete/i);
    parked=await exerciseCurtain(order,swing,expected,parked);
    const [,answer]=completedDial[order[2]];
    assert.deepEqual(frequencies(await inversionInput('Call','g')),expected(swing[answer]),'Replaying returns to stamp three');
    await checkDuetStamps(order,0,true,true);
    return parked;
  }

  async function openCurtain(order,side) {
    for (const motion of [...order].reverse()) {
      const [lead,answer]=completedDial[motion];
      await duetInput('Call',side);
      await duetInput(directions[Math.sign(answer-lead)+1],side);
    }
    for (const motion of [...order].reverse()) {
      const [lead,answer]=completedDial[motion];
      await inversionInput('Call',side);
      await inversionInput(directions[Math.sign(lead-answer)+1],side);
    }
    for (const role of ['Answer','Lead','Answer']) {
      await curtainInput(role,side);
      await curtainInput('Reply',side);
    }
    await musicInput('rw','Play',side);
    assert.equal(await id('rwFig_'+side).locator('[data-phase="played"]').count(),1);
  }

  async function exerciseRepriseDuet(order,swing,expected) {
    const stored=await savedFolio();
    let parked=await id('folioStatus_p').textContent();
    const reverse=[...order].reverse();
    for (const [beat,motion] of reverse.entries()) {
      const side=beat===1?'g':'p';
      const [lead,answer]=completedDial[motion];
      const direction=directions[Math.sign(answer-lead)+1];
      await checkDuetStamps(order,beat,false);
      await id('rd'+direction+'_'+side).evaluate(button=>button.click());
      assert.deepEqual(await tones(),[],'An answer before a call produces no sound');
      await checkDuetStamps(order,beat,false);
      for (let listen=0;listen<2;listen++) {
        const heard=await duetInput('Call',side);
        assert.deepEqual(frequencies(heard),expected(swing[lead]),'The call sounds only the printed lead panel');
        await checkDuetStamps(order,beat,true);
      }
      const status=await id('rdStatus_'+side).textContent();
      for (const cue of ['Stamp '+(3-beat),'Lead panel '+(lead+1),'answer panel '+(answer+1)]) assert(status.includes(cue),status);
      const wrong=directions[(directions.indexOf(direction)+1)%directions.length];
      assert.deepEqual(await duetInput(wrong,side),[],'An incorrect answer remains silent');
      await checkDuetStamps(order,beat,true);
      if (beat===1) {
        await tap(id('folioPlay_'+side));
        await tones();
        const advanced=await id('folioStatus_'+side).textContent();
        assert.notEqual(advanced,parked,'Paper can still be read while an answer is pending');
        parked=advanced;
        await checkDuetStamps(order,beat,true);
      }
      assert.deepEqual(frequencies(await duetInput(direction,side)),expected(swing[answer]),
        'The correct reply sounds only the printed answer panel');
      await checkDuetStamps(order,beat+1,false);
      const result=await id('rdStatus_'+side).textContent();
      assert(result.includes(direction) && result.includes('Panel '+(answer+1)),result);
      assert.equal(await id('folioStatus_'+side).textContent(),parked,'The duet cannot advance the paper reader');
    }
    assert.match(await id('rdStatus_p').textContent(),/Duet complete/i);
    parked=await exerciseInversion(order,swing,expected,parked);
    const [lead]=completedDial[reverse[0]];
    assert.deepEqual(frequencies(await duetInput('Call','g')),expected(swing[lead]),'Replay calls from stamp three');
    await checkDuetStamps(order,0,true);
    assert.deepEqual(await duetInput('Reset','g'),[],'Clearing only the duet is silent');
    await checkDuetStamps(order,0,false);
    await checkReprise(order,3,false);
    await checkProof(order,false);
    assert.deepEqual(await savedFolio(),stored);
    assert.equal(await id('folioStatus_g').textContent(),parked);
    await duetInput('Call','g');
    return parked;
  }

  async function checkReprise(order, played, active) {
    if (played!==3) await checkDuetLocked();
    const reverse=[...order].reverse();
    for (const side of ['p','g']) {
      assert.equal(await id('repriseBoard_'+side).getAttribute('hidden'),null);
      const fig=id('repriseFig_'+side);
      const source=await fig.locator('[data-reprise-source]').evaluateAll(nodes=>nodes.map(n=>
        [Number(n.dataset.repriseSource),n.dataset.motion]));
      assert.deepEqual(source,order.map((motion,i)=>[i+1,motion]),'Source stamps retain proof order');
      const beats=await fig.locator('[data-reprise-beat]').evaluateAll(nodes=>nodes.map(n=>
        [Number(n.dataset.repriseBeat),n.dataset.played,n.dataset.current,n.dataset.motion || null]));
      assert.deepEqual(beats,reverse.map((motion,i)=>[i+1,String(i<played),String(active && i===played),
        i<played?motion:null]),'Both printed lanes show the same reverse-order performance');
      for (const motion of order)
        assert.equal(await id('reprise'+motion+'_'+side).isEnabled(),active);
      assert.equal(await id('repriseStatus_'+side).getAttribute('role'),'status');
      assert.equal(await fig.getAttribute('role'),'img');
      const message=await id('repriseStatus_'+side).textContent();
      const label=await fig.getAttribute('aria-label');
      assert(label.includes(order.join(', ')) && /right to left/i.test(label),label);
      for (const [i,motion] of reverse.slice(0,played).entries()) {
        const [lead,answer]=completedDial[motion];
        assert(label.includes('Chord '+(i+1)+' played '+motion+'. Lead '+(lead+1)+'/7 → answer '+(answer+1)+'/7'),label);
      }
      if (active) assert(label.includes('Chord '+(played+1)+' is next'),label);
      assert.equal(await id('repriseReset_'+side).isEnabled(),active || played===3);
      if (active) {
        assert(message.includes('Beat '+(played+1)+'/3'),message);
        assert(message.includes('stamp '+(3-played)),message);
      }
      if (played && !active) assert.match(message,/Reprise complete/i);
    }
  }

  async function exerciseReprise(order,swing,expected) {
    const reverse=[...order].reverse();
    const stored=await savedFolio();
    let parked=await id('folioStatus_p').textContent();
    await checkReprise(order,0,false);
    assert.deepEqual(await repriseInput('Start','g'),[],'Starting is silent');
    for (const [beat,motion] of reverse.entries()) {
      const side=beat%2?'p':'g';
      await checkReprise(order,beat,true);
      if (beat===1) {
        assert.deepEqual(await repriseInput('Start',side),[],'Checking the active beat is silent');
        await checkReprise(order,beat,true);
        await tap(id('folioPlay_'+side));
        await tones();
        const advanced=await id('folioStatus_'+side).textContent();
        assert.notEqual(advanced,parked,'Ordinary reading advances its own cursor during a reprise');
        parked=advanced;
        await checkReprise(order,beat,true);
      }
      const wrong=reverse[(beat+1)%3];
      assert.deepEqual(await repriseInput(wrong,side),[],'A wrong motion plays no pitches');
      await checkReprise(order,beat,true);
      assert.match(await id('repriseStatus_'+side).textContent(),/Try again/i);
      const [lead,answer]=completedDial[motion];
      const chord=[...new Set([...expected(swing[lead]),...expected(swing[answer])])].sort((a,b)=>a-b);
      const heard=await repriseInput(motion,side);
      assert.deepEqual(frequencies(heard),chord,'Original folio pitches for '+motion);
      if (!touch) assert.equal(new Set(heard.map(note=>note.time)).size,1,'The chord shares one onset');
      await checkReprise(order,beat+1,beat<2);
      for (const panel of ['p','g']) {
        const status=await id('repriseStatus_'+panel).textContent();
        assert(status.includes(motion),status);
        assert(status.includes('Lead '+(lead+1)+'/7 → answer '+(answer+1)+'/7'),status);
        assert.equal(await id('folioStatus_'+panel).textContent(),parked,'Reprise leaves the folio cursor parked');
      }
      await checkProof(order,false);
    }
    parked=await exerciseRepriseDuet(order,swing,expected);
    assert.deepEqual(await repriseInput('Start','p'),[],'Replay starts silently');
    await checkReprise(order,0,true);
    await repriseInput(reverse[0],'p');
    assert.deepEqual(await repriseInput('Reset','p'),[],'Resetting the reprise is silent');
    await checkReprise(order,0,false);
    await checkProof(order,false);
    assert.deepEqual(await savedFolio(),stored,'The saved folio survives reprise replay and reset');
    assert.equal(await id('folioStatus_p').textContent(),parked);
  }

  async function checkRepriseLocked() {
    await checkDuetLocked();
    for (const side of ['p','g']) {
      assert(await id('repriseBoard_'+side).isHidden(),'Reprise requires a sealed soundcheck');
      for (const action of ['Start','Reset',...dialMotions]) assert(await id('reprise'+action+'_'+side).isDisabled());
      assert.equal(await id('repriseFig_'+side).locator('[data-reprise-beat]').count(),0);
    }
  }

  async function exerciseSoundcheck(swing,expected) {
    const earned=[];
    const order=['Cross','Return','Meet']; // Printed beats 1, 2 and 4 of the Cross refrain.
    const parked=await id('folioStatus_p').textContent();
    await checkProof([],false);
    await checkRepriseLocked();
    for (const [round,motion] of order.entries()) {
      const side=round===1?'g':'p';
      await tap(page.getByRole('tab',{name:side==='p'?'Postcard Pairs':'Guide',exact:true}));
      const listen=id('soundcheckListen_'+side);
      const [lead,answer]=completedDial[motion];
      const chord=[...new Set([...expected(swing[lead]),...expected(swing[answer])])].sort((a,b)=>a-b);
      for (let attempt=0;attempt<(round===0?2:1);attempt++) {
        if (touch) await tap(listen);
        else await listen.press('Enter');
        const notes=await tones();
        assert.deepEqual(frequencies(notes),chord,'Listen uses the original printed pair');
        if (!touch) assert.equal(new Set(notes.map(n=>n.time)).size,1);
        for (const panel of ['p','g']) {
          const cue=await id('soundcheckStatus_'+panel).textContent();
          assert(cue.includes('Round '+(round+1)+'/3'),cue);
          assert(cue.includes('Lead '+(lead+1)+'/7 → answer '+(answer+1)+'/7'),cue);
          assert(!cue.includes(motion),'The clue must not give away '+motion+': '+cue);
          assert(!(await id('soundcheckFig_'+panel).getAttribute('aria-label')).includes(motion),
            'The accessible clue must not reveal the unanswered motion');
        }
      }
      await checkProof(earned,true);
      const wrong=order[(round+1)%3];
      await tap(id('soundcheck'+wrong+'_'+side));
      assert.deepEqual(await tones(),[],'Wrong answers are silent');
      await checkProof(earned,true);
      const pick=id('soundcheck'+motion+'_'+side);
      if (touch) await tap(pick);
      else await pick.press('Enter');
      assert.deepEqual(await tones(),[],'Stamping is silent');
      earned.push(motion);
      await checkProof(earned,false);
      if (earned.length<3) await checkRepriseLocked();
    }
    assert(await id('soundcheckListen_p').isDisabled(),'A completed soundcheck stops cue playback');
    assert.deepEqual(await tones(),[],'The finished strip is silent');
    assert.match(await id('soundcheckStatus_p').textContent(),/Soundcheck complete/i);
    assert.equal(await id('folioStatus_p').textContent(),parked,'Soundcheck preserves the paper reading cursor');
    await exerciseReprise(order,swing,expected);
    await repriseInput('Start','p');
    await repriseInput('Meet','p');
    await tap(id('soundcheckReset_p'));
    assert.deepEqual(await tones(),[]);
    await checkProof([],false);
    await checkRepriseLocked();
    // The replacement print must clear the partial rewind as well as its parent games.
    await tap(id('soundcheckListen_p'));
    await tones();
    await tap(id('soundcheckCross_p'));
    await checkProof(['Cross'],false);
    for (const motion of order.slice(1)) {
      await tap(id('soundcheckListen_p'));
      await tones();
      await tap(id('soundcheck'+motion+'_p'));
    }
    await repriseInput('Start','p');
    for (const motion of [...order].reverse()) await repriseInput(motion,'p');
    await openCurtain(order,'p');
  }

  async function exerciseRondo(swing, expected) {
    async function conduct(refrain, beat) {
      const side = beat % 2 ? 'p' : 'g';
      await tap(page.getByRole('tab',{name:side==='p'?'Postcard Pairs':'Guide',exact:true}));
      const parkedDial = await id('dialStatus_'+side).textContent();
      const parkedBox = await id('boxStatus_'+side).textContent();
      const button = id('rondoPlay_'+side);
      if (touch) await tap(button);
      else await button.press('Enter');
      const motion = phrases[refrain][beat-1];
      const [lead,answer] = completedDial[motion];
      const heard = await tones();
      const chord = [...new Set([...expected(swing[lead]),...expected(swing[answer])])].sort((a,b)=>a-b);
      assert.deepEqual(frequencies(heard),chord,'Recorded pitches on beat '+beat);
      if (!touch) assert.equal(new Set(heard.map(n=>n.time)).size,1);
      for (const panel of ['g','p']) {
        const status = await id('rondoStatus_'+panel).textContent();
        const fig = id('rondoFig_'+panel);
        const cue = 'Beat '+beat+'/5 · '+motion+' · lead '+(lead+1)+'/7 · '+cornerNames[swing[lead]]+
          ' + answer '+(answer+1)+'/7 · '+cornerNames[swing[answer]];
        assert(status.includes(cue),status);
        assert((await fig.getAttribute('aria-label')).includes(cue));
        assert(status.includes(beat<5?'Next: '+phrases[refrain][beat]+'.':'Phrase complete.'));
        const beads = await fig.locator('[data-rondo-beat]').evaluateAll(nodes =>
          nodes.map(n=>[Number(n.dataset.rondoBeat),n.dataset.motion,n.dataset.played==='true']));
        assert.deepEqual(beads,phrases[refrain].map((m,i)=>[i+1,m,i+1===beat]));
        assert.equal(await id('boxStatus_'+panel).textContent(),parkedBox,'Conducting preserves the crank');
        assert.equal(await id('dialStatus_'+panel).textContent(),parkedDial,'Conducting preserves the recital');
      }
    }

    assert.match(await id('rondoStatus_p').textContent(),/Refrain: Meet\. Next: Meet\./);
    assert(await id('folioPrint_p').isDisabled(),'Capturing the dial alone earns no print');
    await conduct('Meet',1);
    // Audition Cross for the next phrase while Meet remains the current refrain.
    await tap(id('dialReplay_p'));
    await tap(id('dialReplay_p'));
    await tones();
    await tap(id('boxTrimEnd_p'));
    await tap(id('boxDuet_p'));
    assert(await id('rondoPlay_p').isDisabled());
    assert(await id('rondoRewind_p').isDisabled());
    await tap(id('boxDuet_p'));
    assert.deepEqual(await tones(),[]);
    for (const beat of [2,3,4]) await conduct('Meet',beat);
    assert(await id('folioPrint_g').isDisabled(),'Four beats still earn no print');
    await conduct('Meet',5);
    assert(await id('folioPrint_p').isEnabled());
    assert.match(await id('rondoStatus_p').textContent(),/Next refrain: Cross/);
    for (const beat of [1,2,3,4,5]) await conduct('Cross',beat);
    await conduct('Cross',1);
    await tap(id('dialReplay_p')); // Return becomes the most recent audition.
    await tones();
    // A full Cross supersedes the unprinted Meet. A partial next phrase and a new audition must not replace it.
    await tap(id('boxDuet_p'));
    assert(await id('folioPrint_p').isDisabled(),'Printing pauses in solo');
    await tap(id('boxDuet_p'));
    const beforePrint=await savedFolio();
    await page.evaluate(()=>{
      const original=Storage.prototype.setItem;
      Storage.prototype.setItem=function() {
        Storage.prototype.setItem=original;
        throw new DOMException('Full storage','QuotaExceededError');
      };
    });
    await tap(id('folioPrint_p'));
    assert.deepEqual(await savedFolio(),beforePrint);
    assert(await id('folioPrint_p').isEnabled(),'A failed save can retry the same claim');
    await tap(id('folioPrint_p'));
    assert.deepEqual(await tones(),[],'Printing is silent');
    const kept=await savedFolio();
    assert.deepEqual(kept,{ver:1,fold:await savedFold(),refrain:1,pairs:completedDial});
    for (const panel of ['p','g']) assert(await id('folioPrint_'+panel).isDisabled(),'A completion grants only one print');
    for (let beat=1;beat<=5;beat++) await playFolio('Cross',beat,swing,expected,beat%2?'p':'g');
    await playFolio('Cross',1,swing,expected,'g');
    await tap(id('folioRewind_g'));
    assert.deepEqual(await tones(),[],'Rewinding the folio is silent');
    await playFolio('Cross',1,swing,expected,'p');
    await exerciseSoundcheck(swing,expected);
    const recital = await id('dialStatus_p').textContent();
    await tap(id('rondoRewind_p'));
    assert.deepEqual(await tones(),[]);
    assert.equal(await id('dialStatus_p').textContent(),recital);
    assert.equal(await id('rondoFig_p').locator('[data-played="true"]').count(),0);
    assert.match(await id('rondoStatus_p').textContent(),/Refrain: Return\. Next: Return\./);
    for (const beat of [1,2,3,4]) await conduct('Return',beat);
    assert(await id('folioPrint_g').isDisabled());
    await conduct('Return',5);
    assert.deepEqual(await savedFolio(),kept,'A new completion leaves the printed folio alone');
    await tap(id('folioPrint_p'));
    assert.deepEqual(await tones(),[]);
    assert.equal((await savedFolio()).refrain,2);
    await checkProof([],false);
    await checkRepriseLocked();
    assert(await id('folioPrint_p').isDisabled());
  }

  async function exerciseDial(swing, expected) {
    assert.equal(await id('rondoPlay_p').count(),1,'The Field Guide offers Dial Rondo');
    const control = name => id(name+'_p');
    const press = async name => tap(control(name));
    const crank = (first,last,step) => crankDuet(swing,expected,first,last,step,'p');
    assert.equal(await control('dialStart').count(),1,'Clockwork Duet exposes the Escapement Dial');
    assert(await control('dialBoard').isHidden());
    await press('boxDuet');
    assert(await control('dialStart').isEnabled());
    if (touch) await press('dialStart');
    else await control('dialStart').press('Enter');
    assert.deepEqual(errors,[],'Arming the dial must render without a page error: '+errors.join(', '));
    assert.deepEqual(await tones(),[]);
    await checkDial({});
    assert(await control('rondoBoard').isHidden(),'A fresh dial must earn all three pairs');

    // A stationary pair in a singleton cannot earn any of the three motions.
    for (let i=0;i<6;i++) await press('boxTrimStart');
    await crank(6,6,6);
    await crank(6,6,6);
    await checkDial({});

    // Restoring and trimming both rewind the range. Even when the previous
    // crank has the exact index of the new last panel it cannot supply Return.
    await press('boxReset');
    await crank(0,6,0);
    await checkDial({});
    for (let i=0;i<3;i++) await press('boxTrimEnd');
    await crank(0,3,0);
    await crank(0,3,1);
    await press('dialReset');
    await crank(0,3,2);
    await press('boxTrimEnd');
    await crank(0,2,0);
    await checkDial({});

    // Panels 2 and 3 have the same pitch but different positions. Arming between
    // the two cranks, or visiting Solo between them, breaks their continuity.
    await press('boxReset');
    await press('boxTrimStart');
    for (let i=0;i<4;i++) await press('boxTrimEnd');
    await crank(1,2,1);
    await press('dialReset');
    assert.deepEqual(await tones(),[]);
    await crank(1,2,2);
    await checkDial({});
    await press('boxDuet');
    assert(await control('dialReplay').isDisabled());
    await press('boxDuet');
    await crank(1,2,1);
    await checkDial({});
    await crank(1,2,2);
    await checkDial({Cross:[2,1]});
    await press('dialReset');
    assert.deepEqual(await tones(),[]);
    await checkDial({});
    await crank(1,2,1);
    await checkDial({});
    await crank(1,2,2);
    await checkDial({Cross:[2,1]});

    // A new loop starts after the old loop's last panel. This is not a Return.
    await press('boxReset');
    for (let i=0;i<3;i++) await press('boxTrimEnd');
    await crank(0,3,0);
    await checkDial({Cross:[2,1]});
    for (const step of [1,2,3,0]) await crank(0,3,step);
    await checkDial({Cross:[2,1],Return:[0,3]});
    await press('boxReset');
    for (const step of [0,1,2,3]) await crank(0,6,step);
    await checkDial(completedDial);
    // A second Meet occurs at panel 2 in this shorter loop. Preserve the first capture.
    for (let i=0;i<4;i++) await press('boxTrimEnd');
    await crank(0,2,0);
    await crank(0,2,1);
    await checkDial(completedDial);
    await exerciseRondo(swing,expected);
    const parked = await control('boxStatus').textContent();
    for (const [index,motion] of [...dialMotions,'Meet'].entries()) {
      const side = index%2===0 ? 'g':'p';
      await tap(page.getByRole('tab',{name:side==='g'?'Guide':'Postcard Pairs',exact:true}));
      const button = id('dialReplay_'+side);
      if (touch) await tap(button);
      else await button.press('Enter');
      const [lead,answer] = completedDial[motion];
      const heard = await tones();
      const chord = [...new Set([...expected(swing[lead]),...expected(swing[answer])])].sort((a,b)=>a-b);
      assert.deepEqual(frequencies(heard),chord);
      if (!touch) assert.equal(new Set(heard.map(n=>n.time)).size,1,'Replayed pair shares one onset');
      for (const k of ['p','g']) {
        const status = await id('dialStatus_'+k).textContent();
        assert(status.includes('Played '+motion+' · lead '+(lead+1)+'/7 · '+cornerNames[swing[lead]]+
          ' + answer '+(answer+1)+'/7 · '+cornerNames[swing[answer]]));
        assert(status.includes('Next '+dialMotions[(index+1)%3]));
        assert.equal(await id('dialFig_'+k).locator('[data-playing="true"]').getAttribute('data-dial-motion'),motion);
        assert.equal(await id('boxStatus_'+k).textContent(),parked,'Replay leaves the live crank parked');
      }
    }
    await press('boxReset');
    await press('boxDuet');
    assert.deepEqual(await tones(),[]);
    assert(await control('dialReplay').isDisabled());
  }

  async function exerciseBox(swing, expected) {
    const load = id('boxLoad_p');
    assert.equal(await load.count(),1,'A kept score exposes Load music box');
    assert(await load.isEnabled());
    assert.equal(await id('boxDuet_p').count(),1,'The music box has a duet coupling');
    assert(await id('boxDuet_p').isDisabled());
    assert(await id('boxCrank_p').isDisabled());
    if (touch) await tap(load);
    else await load.press('Enter');
    assert.deepEqual(await tones(),[]);
    assert(await load.isDisabled());
    await checkBox(swing,0,6,0);

    assert.equal(await id('boxDuet_p').getAttribute('aria-pressed'),'false');
    await exerciseDuet(swing,expected);
    await exerciseDial(swing,expected);

    // Move off the first tooth before adjusting either end. Each trim must rewind the barrel.
    await crankBox(0,swing,expected,'p');
    await tap(id('boxTrimEnd_p'));
    assert.deepEqual(await tones(),[]);
    await checkBox(swing,0,5,0);
    await tap(id('boxTrimEnd_p'));
    await tap(id('boxTrimEnd_p'));
    await tap(id('boxTrimStart_p'));
    assert.deepEqual(await tones(),[]);
    await checkBox(swing,1,3,1);

    // The first two selected teeth have the same corner; the third has a different pulse.
    for (const step of [1,2,3,1]) {
      const panel = step===2 ? 'g' : 'p';
      await tap(page.getByRole('tab',{name:panel==='p'?'Postcard Pairs':'Guide',exact:true}));
      await crankBox(step,swing,expected,panel);
      await checkBox(swing,1,3,step===3?1:step+1,step);
    }
    await tap(id('boxTrimStart_p'));
    await tap(id('boxTrimEnd_p'));
    assert.deepEqual(await tones(),[]);
    await checkBox(swing,2,2,2);
    for (let count=0;count<2;count++) {
      await crankBox(2,swing,expected,'p');
      await checkBox(swing,2,2,2,2);
    }
    await tap(id('boxReset_p'));
    assert.deepEqual(await tones(),[]);
    await checkBox(swing,0,6,0);
    await tap(id('boxTrimStart_p'));
    assert.deepEqual(await tones(),[]);
    await crankBox(1,swing,expected,'p');
    await checkBox(swing,1,6,2,1);
  }

  const codaSteps = async expected => {
    for (const panel of ['g','p']) {
      const dial = id('pendulumFig_'+panel).locator('[data-pendulum-steps]');
      assert.equal(await dial.getAttribute('data-pendulum-steps'),String(expected));
    }
  };
  assert.equal(await id('spotStart_p').count(),1,'The Field Guide offers Playbill Spotlight');
  assert.equal(await id('roundBoard_p').count(),1,'The Field Guide offers Rosette Round');
  assert.equal(await id('wtBoard_p').count(),1);
  assert(await id('wtBoard_p').isHidden());
  assert.equal(await id('wcBoard_p').count(),1);
  assert(await id('wcBoard_p').isHidden(),'A fresh guide cannot start a cadence');
  assert(await id('roundBoard_p').isHidden(),'A fresh player must first keep a rosette');
  assert.equal(await id('roseKeep_p').count(),1,'The Field Guide offers Encore Rosette');
  assert(await id('roseBoard_p').isHidden());
  assert(await id('roseKeep_p').isDisabled());
  assert(await id('rosePlay_p').isDisabled());
  assert.equal(await id('encoreStart_p').count(),1,'The Field Guide offers Medley Encore');
  assert(await id('encoreBoard_p').isHidden());
  assert(await id('encoreStart_p').isDisabled());
  assert(await id('encoreSubmit_p').isDisabled());
  assert.equal(await id('medleyPin_p').count(),1,'The Field Guide offers Marquee Medley');
  assert(await id('medleyBoard_p').isHidden());
  assert(await id('medleyPin_p').isDisabled());
  assert(await id('medleyPlay_p').isDisabled());
  assert.equal(await id('marqueeNext_p').count(),1,'The Field Guide offers Spotlight Marquee');
  assert(await id('marqueeNext_p').isDisabled());
  assert(await id('marqueePrev_p').isDisabled());
  assert(await id('spotBoard_p').isHidden());
  assert(await id('spotLead_p').isDisabled());
  assert.equal(await id('pbKeep_p').count(),1,'The Field Guide offers Rewind Playbill');
  assert(await id('pbPlay_p').isDisabled());
  assert(await id('pbKeep_p').isDisabled());
  assert.equal(await id('rwPlay_p').count(),1,'The Field Guide offers Curtain Rewind');
  assert.equal(await id('ccLead_p').count(),1,'The Field Guide offers Duet Curtain Call');
  assert.equal(await id('diCall_p').count(),1,'The Field Guide offers Duet Inversion');
  assert.equal(await id('rdCall_p').count(),1,'The Field Guide offers Reprise Duet');
  assert.equal(await id('repriseStart_p').count(),1,'The Field Guide offers Soundcheck Reprise');
  await checkRepriseLocked();
  assert.equal(await id('soundcheckListen_p').count(),1,'The Field Guide offers Folio Soundcheck');
  assert(await id('soundcheckBoard_p').isHidden());
  assert.equal(await id('folioPrint_p').count(),1,'The Field Guide offers Rondo Folio');
  assert(await id('lcBoard_p').isHidden());
  assert(await id('cnBoard_p').isHidden());
  assert(await id('hearthBoard_p').isHidden());
  assert(await id('windowBoard_p').isHidden());
  assert(await id('mosaicBoard_p').isHidden());
  assert(await id('pendulumBoard_p').isHidden());
  assert(await id('melodyBoard_p').isHidden());
  assert(await id('foldBoard_p').isHidden());
  assert(await id('boxBoard_p').isHidden());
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
  assert(await id('cnStart_g').isVisible());
  assert(await id('cnOne_g').isDisabled());
  await tap(id('cnStart_g'));
  assert.match(await id('cnStatus_g').innerText(),/Pulse 1\/4 · Print: Half Moon · Echo: rest/);
  assert.deepEqual(await tones(),[]);
  const pulses = [second, first, double, double];
  const counts = [1,1,2,2];
  for (let i=0;i<4;i++) {
    const panel = i%2 ? 'p' : 'g';
    await tap(page.getByRole('tab',{name:panel==='p'?'Postcard Pairs':'Guide',exact:true}));
    const one = id('cnOne_'+panel), two = id('cnTwo_'+panel);
    await tap(counts[i]===1 ? two : one);
    assert.match(await id('cnStatus_'+panel).innerText(),/Try the same pulse again/);
    assert.deepEqual(await tones(),[]);
    await tap(counts[i]===1 ? one : two);
    const heard = await tones();
    assert.deepEqual(heard.map(n=>n.hz).sort((a,b)=>a-b),pulses[i].map(n=>n.hz).sort((a,b)=>a-b));
    if (!touch) assert.equal(new Set(heard.map(n=>n.time)).size,1);
    for (const k of ['p','g'])
      assert.equal(await page.locator('#cnFig_'+k+' [data-lamp="'+i+'"]').getAttribute('data-flames'),String(counts[i]));
  }
  assert.match(await id('cnStatus_p').innerText(),/Canon complete/);
  assert(await id('cnOne_p').isDisabled());
  assert(await id('lcPad0_p').isDisabled());
  await tap(id('lcStart_p'));
  assert.match(await id('lcStatus_p').innerText(),/Turn 1\/4 · Facing North/);
  const route = [3,2,3,0];
  for (let i=0;i<4;i++) {
    const panel = i%2 ? 'p' : 'g';
    await tap(page.getByRole('tab',{name:panel==='p'?'Postcard Pairs':'Guide',exact:true}));
    await tap(id('lcPad'+((route[i]+2)%4)+'_'+panel));
    assert.match(await id('lcStatus_'+panel).innerText(),/Try that turn again/);
    assert.deepEqual(await tones(),[]);
    await tap(id('lcPad'+route[i]+'_'+panel));
    const heard=await tones();
    assert.deepEqual(heard.map(n=>n.hz).sort((a,b)=>a-b),pulses[i].map(n=>n.hz).sort((a,b)=>a-b));
    if (!touch) assert.equal(new Set(heard.map(n=>n.time)).size,1);
    for (const k of ['g','p']) assert.equal(await page.locator('#lcFig_'+k+' [data-turn]').count(),i+1);
  }
  assert.match(await id('lcStatus_p').innerText(),/Route complete · Final bearing: North/);
  assert(await id('waypointMark3_p').isDisabled());
  for (let i=0;i<4;i++) {
    const panel=i%2?'p':'g';
    await tap(page.getByRole('tab',{name:panel==='p'?'Postcard Pairs':'Guide',exact:true}));
    await tap(id('waypointSight_'+panel));
    const heard=await tones();
    assert.deepEqual(heard.map(n=>n.hz).sort((a,b)=>a-b),pulses[i].map(n=>n.hz).sort((a,b)=>a-b));
    const clue=['West','South','West','North'][i];
    for (const k of ['p','g']) {
      assert((await id('waypointStatus_'+k).textContent()).includes('One block '+clue));
      assert.equal(await page.locator('#waypointFig_'+k+' [data-leg]').count(),i===3?0:i+1);
    }
  }
  await tap(id('waypointMark4_p'));
  assert.match(await id('waypointStatus_p').innerText(),/Try another marker/);
  await tap(id('waypointSight_p'));
  assert.match(await id('waypointStatus_p').innerText(),/Step 1.4/);
  for (let i=0;i<3;i++) await tap(id('waypointSight_p'));
  await tones();
  await tap(id('waypointMark3_p'));
  assert.match(await id('waypointStatus_p').innerText(),/Waypoint sealed · West/);
  assert.equal(await page.locator('#waypointFig_p [data-leg]').count(),4);
  assert.deepEqual(await tones(),[]);
  const homeRoute=[2,1,0,1];
  for (let i=0;i<4;i++) {
    const panel=i%2?'p':'g';
    await tap(page.getByRole('tab',{name:panel==='p'?'Postcard Pairs':'Guide',exact:true}));
    const wrong=(homeRoute[i]+2)%4;
    // At the west border, the west control is disabled. North/south still provide a legal miss.
    const candidate=id('homeLightPad'+wrong+'_'+panel);
    await tap(await candidate.isEnabled()?candidate:id('homeLightPad2_'+panel));
    assert.match(await id('homeLightStatus_'+panel).innerText(),/Try another step/);
    assert.deepEqual(await tones(),[]);
    await tap(id('homeLightPad'+homeRoute[i]+'_'+panel));
    const heard=await tones();
    assert.deepEqual(heard.map(n=>n.hz).sort((a,b)=>a-b),pulses[3-i].map(n=>n.hz).sort((a,b)=>a-b));
    for (const k of ['g','p']) assert.equal(await page.locator('#homeLightFig_'+k+' [data-home-light]').count(),i+1);
  }
  assert.match(await id('homeLightStatus_p').innerText(),/Homeward Lights complete/);
  assert(await id('homeLightPad1_p').isDisabled());
  const hearth = () => page.evaluate(k=>JSON.parse(localStorage.getItem(k)||'{}').hearth,key);
  assert(await id('hearthPlay_p').isDisabled());
  await tap(id('hearthStamp_p'));
  const firstCard=await hearth();
  assert.equal(firstCard.swatch.flower,'Tide');
  assert.equal(await page.locator('#hearthFig_p [data-card-lamp]').count(),4);
  assert(await id('hearthStamp_p').isDisabled());
  for (let i=0;i<5;i++) {
    await tap(id('hearthView_p'));
    assert.deepEqual(await tones(),[]);
    assert.equal(await page.locator('#hearthFig_p [data-playing]').count(),0);
    await tap(id('hearthPlay_p'));
    assert.match(await id('hearthStatus_p').innerText(),new RegExp('Lamp '+(i%4+1)+'/4'));
    const heard=await tones();
    assert.deepEqual(heard.map(n=>n.hz).sort((a,b)=>a-b),pulses[3-i%4].map(n=>n.hz).sort((a,b)=>a-b));
    for (const k of ['g','p']) assert.equal(await page.locator('#hearthFig_'+k+' [data-card-lamp="'+(i%4)+'"] [data-playing]').count(),1);
  }
  for (let pane=0;pane<4;pane++) {
    const panel=pane%2?'p':'g';
    await tap(page.getByRole('tab',{name:panel==='p'?'Postcard Pairs':'Guide',exact:true}));
    const twin=pane<2;
    await tap(id('window'+(twin?'Single':'Twin')+'_'+panel));
    assert.deepEqual(await tones(),[]);
    assert.match(await id('windowStatus_'+panel).innerText(),new RegExp('Try pane '+(pane+1)+' again'));
    await tap(id('window'+(twin?'Twin':'Single')+'_'+panel));
    assert.deepEqual((await tones()).map(n=>n.hz).sort((a,b)=>a-b),pulses[3-pane].map(n=>n.hz).sort((a,b)=>a-b));
    for(const k of ['p','g']) {
      assert.equal(await page.locator('#windowFig_'+k+' [data-lit="true"]').count(),pane+1);
      assert.equal(await page.locator('#windowFig_'+k+' [data-center-light]').count(),pane===3?1:0);
    }
  }
  assert(await id('mosaicTile0_p').isDisabled());
  let previousFold, previousPulse, previousSwing, previousExpected;
  for (const [light,order] of [['Dawn',[1,0,3,2]],['Dusk',[2,3,0,1]]]) {
    await tap(id('mosaic'+light+'_p'));
    assert.deepEqual(await tones(),[]);
    for (let i=0;i<4;i++) {
      const panel=i%2?'p':'g';
      await tap(page.getByRole('tab',{name:panel==='p'?'Postcard Pairs':'Guide',exact:true}));
      await tap(id('mosaicTile'+order[(i+1)%4]+'_'+panel));
      assert.match(await id('mosaicStatus_'+panel).innerText(),/Try again/);
      assert.deepEqual(await tones(),[]);
      await tap(id('mosaicTile'+order[i]+'_'+panel));
      assert.deepEqual((await tones()).map(n=>n.hz).sort((a,b)=>a-b),pulses[3-i].map(n=>n.hz).sort((a,b)=>a-b));
      for (const k of ['g','p']) {
        const fig=id('mosaicFig_'+k);
        assert.equal(await fig.locator('[data-shadow="'+order[i]+'"][data-lit="true"]').count(),1);
        assert.equal(await fig.locator('[data-lit="true"]').count(),i+1);
        assert.equal(await fig.locator('[data-mosaic-star]').count(),i===3?1:0);
      }
    }
    assert.match(await id('mosaicStatus_p').innerText(),/Shadow Mosaic complete/);
    assert(await id('melodyPlay_p').isDisabled());
    assert(await id('melodyClear_p').isDisabled());
    const phrase=light==='Dawn' ? [2,0,0,3] : [0,2,2,1];
    const expected=corner=>pulses[3-order.indexOf(corner)].map(note=>note.hz).sort((a,b)=>a-b);
    for (let i=0;i<4;i++) {
      const panel=i%2?'p':'g';
      await tap(page.getByRole('tab',{name:panel==='p'?'Postcard Pairs':'Guide',exact:true}));
      assert(await id('pendulumBoard_'+panel).isHidden());
      await tap(id('melodyTile'+phrase[i]+'_'+panel));
      assert.deepEqual((await tones()).map(note=>note.hz).sort((a,b)=>a-b),expected(phrase[i]));
      for (const k of ['g','p']) {
        const fig=id('melodyFig_'+k);
        assert.equal(await fig.locator('[data-beat]').count(),i+1);
        assert.equal(await fig.locator('[data-beat="'+i+'"][data-corner="'+phrase[i]+'"]').count(),1);
      }
    }
    assert(await id('melodyTile0_p').isDisabled());
    for(let i=0;i<5;i++) {
      await tap(id('melodyPlay_p'));
      assert.deepEqual((await tones()).map(note=>note.hz).sort((a,b)=>a-b),expected(phrase[i%4]));
      assert.equal(await id('melodyFig_p').locator('[data-beat="'+(i%4)+'"] [data-playhead]').count(),1);
    }
    assert(await id('pendulumBoard_p').isVisible());
    assert(await id('pendulumTile0_p').isDisabled());
    await tap(id('pendulumStart_p'));
    assert.deepEqual(await tones(),[]);
    await codaSteps(0);

    await tap(id('pendulumTile'+phrase[0]+'_p'));
    await tones();
    await codaSteps(1);
    const start = id('pendulumStart_p');
    if (touch) await tap(start);
    else await start.press('Enter');
    assert.deepEqual(await tones(),[]);
    await codaSteps(0);

    const swing = [phrase[0],phrase[1],phrase[2],phrase[3],phrase[2],phrase[1],phrase[0]];
    for (let step=0; step<swing.length; step++) {
      const corner=swing[step];
      const panel=step%2===0?'p':'g';
      await tap(page.getByRole('tab',{name:panel==='p'?'Postcard Pairs':'Guide',exact:true}));
      await tap(id('pendulumTile'+((corner+1)%4)+'_'+panel));
      assert.deepEqual(await tones(),[]);
      await codaSteps(step);
      const keep=id('foldKeep_'+panel);
      assert(await keep.isHidden() || await keep.isDisabled());
      const tile=id('pendulumTile'+corner+'_'+panel);
      if (!touch && step===3) await tile.press('Enter');
      else await tap(tile);
      assert.deepEqual((await tones()).map(note=>note.hz).sort((a,b)=>a-b),expected(corner));
      await codaSteps(step+1);
      if (step===3) {
        assert.match(await id('pendulumStatus_'+panel).innerText(),/return|turn back/i);
        assert.match(await id('pendulumFig_'+panel).getAttribute('aria-label'),/return|turn back/i);
        await tap(id('melodyPlay_'+panel));
        await tones();
        await codaSteps(4);
      }
    }
    assert.match(await id('pendulumStatus_p').innerText(),/Pendulum Coda complete/i);
    const keep=id('foldKeep_p');
    assert(await keep.isEnabled());
    if (previousFold) {
      await page.evaluate(() => {
        const original = Storage.prototype.setItem;
        Storage.prototype.setItem = function() {
          Storage.prototype.setItem = original;
          throw new DOMException('Full storage','QuotaExceededError');
        };
      });
      await tap(keep);
      assert.match(await id('foldStatus_p').innerText(),/could not|couldn.t|retry|storage/i);
      assert.deepEqual(await savedFold(),previousFold);
      assert(await keep.isEnabled());
      // The old loaded barrel is still parked on panel 3 through recomposition and failed replacement.
      await checkDuet(previousSwing,1,6,2);
      await checkDial(completedDial);
      await crankDuet(previousSwing,previousExpected,1,6,2,'p');
      // A failed replacement must preserve the copy being read as well as its stored data.
      const oldCue=id('foldFig_p').locator('[data-fold-panel="0"]');
      assert.equal(await oldCue.getAttribute('data-corner'),String(previousFold.tiles[0]));
    }
    if (touch) await tap(keep);
    else await keep.press('Enter');
    assert.deepEqual(await tones(),[]);
    const card=await savedFold();
    assert(await id('dialBoard_p').isHidden(),'Keeping a replacement unloads the old dial');
    assert(await id('rondoBoard_p').isHidden(),'Replacing the fold clears its rondo');
    if (previousFold) {
      assert.deepEqual((await savedFolio()).fold,previousFold,'A new score leaves the old printed copy intact');
      await playFolio('Return',1,previousSwing,previousExpected,'p');
    }
    assert.deepEqual(card,{ver:1,strip:firstCard,light,tiles:phrase});
    for (const side of ['p','g']) {
      assert(await id('foldKeep_'+side).isDisabled());
      const fig=id('foldFig_'+side);
      const corners=await fig.locator('[data-fold-panel]').evaluateAll(nodes=>nodes.map(n=>Number(n.dataset.corner)));
      assert.deepEqual(corners,swing);
      assert.match(await fig.getAttribute('aria-label'),new RegExp(swing.map(c=>cornerNames[c]).join('.*'),'i'));
    }
    for (let step=0;step<swing.length;step++) {
      const side=step%2?'g':'p';
      await tap(page.getByRole('tab',{name:side==='p'?'Postcard Pairs':'Guide',exact:true}));
      await playFold(step,swing[step],expected(swing[step]),side);
      if (step===1 || step===3) {
        await tap(id('foldQuiet_'+side));
        assert.deepEqual(await tones(),[]);
        const next=step+1;
        const nextLabel=new RegExp('Next swing '+(next+1)+'/7 · '+cornerNames[swing[next]],'i');
        for (const k of ['g','p']) {
          const status=await id('foldStatus_'+k).textContent();
          assert.match(status,/quiet/i);
          assert.match(status,nextLabel);
          const fig=id('foldFig_'+k);
          assert.match(await fig.getAttribute('aria-label'),nextLabel);
          assert.equal(await fig.locator('[data-playing="true"]').count(),0);
          assert.equal(await fig.locator('[data-next="true"]').getAttribute('data-fold-panel'),String(next));
        }
      }
    }
    await exerciseBox(swing,expected);
    await tap(id('boxDuet_p'));
    assert.deepEqual(await tones(),[]);
    await tap(id('melodyClear_p'));
    await checkDuet(swing,1,6,2);
    previousSwing=swing;
    previousExpected=expected;
    assert(await id('pendulumBoard_p').isHidden());
    assert.deepEqual(await savedFold(),card);
    await playFold(0,swing[0],expected(swing[0]),'p');
    previousFold=card;
    previousPulse=expected(swing[0]);
    assert.deepEqual(await tones(),[]);
    assert.equal(await id('melodyFig_g').locator('[data-beat]').count(),0);
    await tap(id('melodyTile0_p'));
    await tones();
    assert(await id('melodyPlay_p').isDisabled());
  }
  await tap(id('windowTwin_p'));
  await tones();
  assert(await id('mosaicBoard_p').isHidden());
  assert(await id('pendulumBoard_p').isHidden());
  assert(await id('melodyBoard_p').isHidden());
  assert.equal(await page.locator('#windowFig_p [data-lit="true"]').count(),1);
  assert(await id('lcPad3_p').isDisabled());
  await tap(id('lcStart_p'));
  assert.equal(await page.locator('#lcFig_p [data-turn]').count(),0);
  assert(await id('waypointBoard_p').isHidden());
  assert(await id('homeLightBoard_p').isHidden());

  await tap(id('cnStart_p'));
  assert.equal(await page.locator('#cnFig_p [data-flames="0"]').count(),4);
  assert(await id('lcBoard_p').isHidden());
  await tap(page.getByRole('tab',{name:'Guide',exact:true}));

  assert.equal(await sharedStrip(),undefined);
  const kept = {ver:1,swatch:{ver:1,flower:'Sun',mark:{ver:1,bearing:0,score:{ver:1,chart:'moon',col:1,role:'harp',note:'moon'}}},pins:[2,2,4]};
  await page.evaluate(([k,strip])=>{
    const data = JSON.parse(localStorage.getItem(k)||'{}');
    localStorage.setItem(k,JSON.stringify({...data,strip}));
  },[key,kept]);
  await page.reload();
  assert(await id('scmPick0_g').isDisabled());
  assert(await id('hearthPlay_g').isEnabled());
  assert(await id('foldBoard_g').isVisible());
  assert(await id('foldKeep_g').isDisabled());
  assert.deepEqual(await savedFold(),previousFold);
  assert(await id('boxLoad_g').isEnabled());
  assert(await id('dialBoard_g').isHidden(),'Reload clears the in-session dial');
  assert(await id('rondoBoard_g').isHidden(),'Reload clears the in-session rondo');
  await playFolio('Return',1,previousSwing,previousExpected,'g');
  assert(await id('boxCrank_g').isDisabled());
  await tap(id('boxLoad_g'));
  assert.deepEqual(await tones(),[]);
  await checkBox(previousSwing,0,6,0);
  assert.equal(await id('boxDuet_g').getAttribute('aria-pressed'),'false');
  await playFold(0,previousFold.tiles[0],previousPulse,'g');
  assert.equal(await page.locator('#windowFig_g [data-lit="true"]').count(),0);
  await tap(id('hearthPlay_g'));
  assert.match(await id('hearthStatus_g').innerText(),/Lamp 1.4/);
  await tones();
  await tap(id('scmKept_g'));
  await tap(id('scmPick0_g'));
  assert.deepEqual(await tones(),[]);
  await tap(id('scmPick2_g'));
  assert.equal((await tones()).length,touch ? 0 : 4);
  assert.match(await id('scmStatus_g').innerText(),/Beat 2\/3 · Printed Both/);
  await tap(id('scmKept_g'));
  assert.equal(await page.locator('#scmFig_g [data-answer]').count(),0);
  for (const key of ['scmPick2_g','scmPick2_g','scmPick0_g']) await tap(id(key));
  await tones();
  await tap(id('cnStart_g'));
  for (let i=0;i<4;i++) {
    await tap(id('cnTwo_g'));
    assert.deepEqual(await tones(),[]);
    await tap(id('cnOne_g'));
    assert.equal((await tones()).length,touch ? 0 : 4);
  }
  assert.match(await id('cnStatus_g').innerText(),/Canon complete/);
  await tap(id('lcStart_g'));
  for (const dir of [3,2,1,0]) {
    await tap(id('lcPad'+dir+'_g'));
    assert.equal((await tones()).length,touch?0:4);
  }
  assert.match(await id('lcStatus_g').innerText(),/Final bearing: North/);
  for (let i=0;i<4;i++) await tap(id('waypointSight_g'));
  await tap(id('waypointMark4_g'));
  assert.match(await id('waypointStatus_g').innerText(),/Waypoint sealed · Desk/);
  await tap(id('homeLightPad2_g'));
  await tap(id('waypointSight_g'));
  assert(await id('homeLightBoard_g').isHidden());
  for(let i=0;i<3;i++) await tap(id('waypointSight_g'));
  await tap(id('waypointMark4_g'));
  assert.match(await id('homeLightStatus_g').innerText(),/Lamp 1.4/);
  for (const dir of [2,3,0,1]) await tap(id('homeLightPad'+dir+'_g'));
  assert.match(await id('homeLightStatus_g').innerText(),/Homeward Lights complete/);
  await page.evaluate(()=>{
    const original=Storage.prototype.setItem;
    Storage.prototype.setItem=function(){Storage.prototype.setItem=original;throw Error('Full storage');};
  });
  await tap(id('hearthStamp_g'));
  assert.match(await id('hearthStatus_g').innerText(),/could not be saved/);
  assert.deepEqual(await hearth(),firstCard);
  assert(await id('hearthStamp_g').isEnabled());
  await tap(id('hearthStamp_g'));
  assert.deepEqual(await hearth(),kept);
  for(let i=0;i<4;i++) await tap(id('windowSingle_g'));
  assert.match(await id('windowStatus_g').innerText(),/Hearth Window complete/);
  await tones();
  await tap(id('mosaicDusk_g'));
  for(const corner of [2,3,0,1]) await tap(id('mosaicTile'+corner+'_g'));
  assert.match(await id('mosaicStatus_g').innerText(),/Shadow Mosaic complete/);
  await tones();
  const unisonPhrase=[1,1,1,0];
  const unisonSwing=[1,1,1,0,1,1,1];
  for(const corner of unisonPhrase) await tap(id('melodyTile'+corner+'_g'));
  const recordedUnison=await tones();
  await tap(id('melodyPlay_g'));
  const playedUnison=await tones();
  assert.equal(recordedUnison.length,playedUnison.length*4);
  if(!touch) assert(playedUnison.length>0);
  assert.match(await id('melodyStatus_g').innerText(),/Beat 1.4 · Northeast/);
  await tap(id('pendulumStart_g'));
  assert.deepEqual(await tones(),[]);
  // Both corners sound the same pitch on this card. Only the recorded corner advances.
  await tap(id('pendulumTile2_g'));
  assert.deepEqual(await tones(),[]);
  await codaSteps(0);
  for (let step=1;step<=7;step++) {
    await tap(id('pendulumTile'+unisonSwing[step-1]+'_g'));
    const heard=await tones();
    assert.deepEqual(heard.map(note=>note.hz),playedUnison.map(note=>note.hz));
    await codaSteps(step);
  }
  assert.match(await id('pendulumStatus_g').innerText(),/Pendulum Coda complete/i);
  assert(await id('foldKeep_g').isEnabled());
  assert.deepEqual(await savedFold(),previousFold);
  // The previous mixed score remains playable even after composing a different unison score.
  const oldSecond=previousFold.tiles[1];
  const oldDuskOrder=[2,3,0,1];
  await playFold(1,oldSecond,frequencies(pulses[3-oldDuskOrder.indexOf(oldSecond)]),'g');
  await crankBox(0,previousSwing,previousExpected,'g');
  await checkBox(previousSwing,0,6,1,0);
  await tap(id('foldKeep_g'));
  assert(await id('boxLoad_g').isEnabled());
  assert(await id('boxCrank_g').isDisabled());
  assert.deepEqual(await savedFold(),{ver:1,strip:kept,light:'Dusk',tiles:unisonPhrase});
  await tap(id('boxLoad_g'));
  assert.equal(await id('boxDuet_g').getAttribute('aria-pressed'),'false');
  for (let i=0;i<3;i++) await tap(id('boxTrimEnd_g'));
  await tap(id('boxDuet_g'));
  assert.deepEqual(await tones(),[]);
  // These corners differ, but the underlying card has the same pitch on both.
  await crankDuet(unisonSwing,()=>frequencies(playedUnison),0,3,0,'g','Echo');
  await playFold(0,1,frequencies(playedUnison),'g');
  await tap(id('pendulumStart_g'));
  await tap(id('pendulumTile1_g'));
  await codaSteps(1);
  await tones();
  await tap(id('mosaicDawn_g'));
  assert.deepEqual(await tones(),[]);
  assert(await id('pendulumBoard_g').isHidden());
  for (const corner of [1,0,3,2]) await tap(id('mosaicTile'+corner+'_g'));
  for (const corner of [0,2,1,3]) await tap(id('melodyTile'+corner+'_g'));
  assert(await id('pendulumBoard_g').isVisible());
  assert(await id('pendulumTile0_g').isDisabled());
  await codaSteps(0);
  assert.deepEqual(await hearth(),kept);
  assert.equal(await page.locator('#windowFig_g [data-lit="true"]').count(),4);
  assert(await id('hearthStamp_g').isDisabled());
  await tap(id('scmSample_g'));
  assert(await id('cnBoard_g').isHidden());
  assert.deepEqual(await sharedStrip(),kept);
  await page.evaluate(k => {
    const state=JSON.parse(localStorage.getItem(k));
    state.fold.tiles[0]=4;
    localStorage.setItem(k,JSON.stringify(state));
  },key);
  await page.reload();
  assert(await id('foldBoard_g').isHidden());
  assert(await id('boxBoard_g').isHidden());
  // A new folio and an invalid live fold cannot change the stored playbill.
  await checkPlaybillReader(keptSequence,0);
  await playPrintedNote(keptSequence,0,'g');
  await playFolio('Return',1,previousSwing,previousExpected,'g');
  await checkProof([],false);
  await tap(id('soundcheckListen_g'));
  assert.deepEqual(frequencies(await tones()),
    [...new Set(completedDial.Return.flatMap(i=>previousExpected(previousSwing[i])))].sort((a,b)=>a-b));
  await tap(id('soundcheckReturn_g'));
  await checkProof(['Return'],false);
  // A valid stored all-unison score has identical audio for all three clues.
  // Distinct original panel positions must still let a muted reader solve it.
  await page.evaluate(k=>{
    const state=JSON.parse(localStorage.getItem(k));
    state.folio.fold.tiles=[0,0,0,0];
    localStorage.setItem(k,JSON.stringify(state));
  },key);
  await page.reload();
  for (const motion of ['Return','Meet','Cross']) {
    await tap(id('soundcheckListen_g'));
    assert.deepEqual(frequencies(await tones()),previousExpected(0));
    const [lead,answer]=completedDial[motion];
    const cue=await id('soundcheckStatus_g').textContent();
    assert(cue.includes('Lead '+(lead+1)+'/7 → answer '+(answer+1)+'/7'),cue);
    await tap(id('soundcheck'+motion+'_g'));
    assert.deepEqual(await tones(),[]);
  }
  const unisonProof=['Return','Meet','Cross'];
  await checkProof(unisonProof,false);
  await exerciseReprise(unisonProof,Array(7).fill(0),previousExpected);
  await repriseInput('Start','g');
  for (const motion of [...unisonProof].reverse()) await repriseInput(motion,'g');
  await openCurtain(unisonProof,'g');
  const unisonFolio=await savedFolio();
  await page.reload();
  await checkRepriseLocked();
  await checkProof([],false);
  assert.deepEqual(await savedFolio(),unisonFolio,'Reload keeps the paper and clears the practice');
  await page.evaluate(k=>{
    const state=JSON.parse(localStorage.getItem(k));
    state.folio.pairs.Cross[0]=7;
    localStorage.setItem(k,JSON.stringify(state));
  },key);
  await page.reload();
  assert(await id('folioPlay_g').isDisabled() || await id('folioBoard_g').isHidden(),'Invalid saved panel cannot play');
  assert(await id('soundcheckBoard_g').isHidden(),'An invalid folio cannot start a soundcheck');
  await checkPlaybillReader(keptSequence,0);
  for (let i=0;i<keptSequence.length;i++) await playPrintedNote(keptSequence,i,'g');
  await exerciseSpotlight(keptSequence);
  await page.evaluate(k=>{
    const state=JSON.parse(localStorage.getItem(k));
    state.playbill.callers[1]='unexpected';
    localStorage.setItem(k,JSON.stringify(state));
  },key);
  await page.reload();
  assert(await id('pbPlay_g').isDisabled(),'An invalid stored role cannot sound a panel');
  assert.equal(await id('pbFig_g').locator('[data-playbill-beat]').count(),0);
  assert(await id('spotBoard_g').isHidden(),'Malformed playbills cannot open a spotlight');
  await checkRepriseLocked();
  assert.deepEqual(await hearth(),kept);
  const beforePortableTest=await page.evaluate(k=>JSON.parse(localStorage.getItem(k)),key);
  // The earned copy can survive with every rehearsal and paper removed.
  const portable=await savedRosette();
  await page.evaluate(({key,portable,touch})=>{
    localStorage.setItem(key,JSON.stringify({rosette:portable,sound:!touch}));
  },{key,portable,touch});
  await page.reload();
  await checkPetals(rosetteSequence,-1);
  assert(await id('wcBoard_p').isHidden(),'A stored rosette must earn a new lap after reload');
  assert(await id('roundEast_p').isDisabled(),'Reload seats a fresh round only on request');
  assert.deepEqual(await musicInput('round','Start','g'),[]);
  await roundStep(rosetteSequence,[1,3],'counterclockwise','p');
  for (const i of [0,1,2,0]) await playPetal(rosetteSequence,i,i===2?'p':'g');
  await checkRound(rosetteSequence,[1,3],'counterclockwise');
  assert(await id('spotBoard_g').isHidden());
  await exercisePitchFixture();
  await page.evaluate(({key,portable,print,previous})=>{
    localStorage.setItem(key,JSON.stringify({...previous,rosette:{...portable,pins:[1,4,1]},playbill:print}));
  },{key,portable,print:keptSnapshot,previous:beforePortableTest});
  await page.reload();
  assert(await id('roundBoard_g').isHidden(),'An invalid saved rosette cannot start a round');
  assert(await id('roseBoard_g').isHidden(),'An invalid saved stamp cannot form a rosette');
  assert(await id('rosePlay_g').isDisabled());
  await checkPlaybillReader(keptSequence,0);
  await checkRepriseLocked();
  assert.deepEqual(await hearth(),kept);
  assert.deepEqual(errors,[]);
  } finally {
    await context.close();
  }
}

async function offlineShortcut(browser, origin, width) {
  const context = await browser.newContext({viewport:{width,height:844},hasTouch:width===390,isMobile:width===390});
  try {
    const page = await context.newPage();
    await page.goto(origin);
    await page.waitForFunction(()=>Boolean(navigator.serviceWorker.controller));
    const shortcut = await page.evaluate(async () => {
      const response = await fetch('/manifest.webmanifest');
      const manifest = await response.json();
      return manifest.shortcuts.find(link=>link.name==='Strip Countermelody').url;
    });
    const button = page.getByRole('link',{name:'Play Crest Tide', exact:true});
    const destination = new URL(await button.getAttribute('href'),origin);
    assert.equal(destination.href,new URL(shortcut,origin).href);
    const homeArt = await page.locator('.chord-seal-preview img').evaluate(img => ({src: img.getAttribute('src'), w: img.naturalWidth, h: img.naturalHeight}));
    assert.deepEqual(homeArt, {src: 'assets/crest-tide.png', w: 802, h: 540}, 'Homepage renders precached 802x540 crest-tide.png');
    await context.setOffline(true);
    const offline = await context.newPage();
    const drawing = await offline.goto(new URL('/assets/crest-tide.png',origin).href);
    assert(drawing.ok() && drawing.fromServiceWorker(),'The new homepage score is cached offline');
    assert.match(drawing.headers()['content-type'],/^image\/png/);
    const response = await offline.goto(destination.href);
    assert(response.ok() && response.fromServiceWorker());
    await offline.locator('#scmSample_p').click();
    await offline.locator('#scmPick1_p').click();
    assert.match(await offline.locator('#scmStatus_p').innerText(),/Beat 2\/3/);
    for (const key of ['scmPick0_p','scmPick2_p','cnStart_p','cnOne_p','cnOne_p','cnTwo_p','cnTwo_p'])
      await offline.locator('#'+key).click();
    assert.match(await offline.locator('#cnStatus_p').innerText(),/Canon complete/);
    for (const key of ['lcStart_p','lcPad3_p','lcPad2_p','lcPad3_p','lcPad0_p']) await offline.locator('#'+key).click();
    assert.match(await offline.locator('#lcStatus_p').innerText(),/Route complete/);
    for (let i=0;i<4;i++) await offline.locator('#waypointSight_p').click();
    await offline.locator('#waypointMark3_p').click();
    assert.match(await offline.locator('#waypointStatus_p').innerText(),/Waypoint sealed · West/);
    for (const dir of [2,1,0,1]) await offline.locator('#homeLightPad'+dir+'_p').click();
    assert.match(await offline.locator('#homeLightStatus_p').innerText(),/Homeward Lights complete/);
    await offline.locator('#hearthStamp_p').click();
    await offline.reload();
    await offline.locator('#hearthPlay_p').click();
    assert.match(await offline.locator('#hearthStatus_p').innerText(),/Lamp 1.4/);
    for(const type of ['Twin','Twin','Single','Single']) await offline.locator('#window'+type+'_p').click();
    assert.match(await offline.locator('#windowStatus_p').innerText(),/Hearth Window complete/);
    await offline.locator('#mosaicDawn_p').click();
    for(const corner of [1,0,3,2]) await offline.locator('#mosaicTile'+corner+'_p').click();
    assert.match(await offline.locator('#mosaicStatus_p').innerText(),/Shadow Mosaic complete/);
    for(const tile of [3,0,0,1]) await offline.locator('#melodyTile'+tile+'_p').click();
    await offline.locator('#melodyPlay_p').click();
    assert.match(await offline.locator('#melodyStatus_p').innerText(),/Beat 1.4 · Southeast/);
    await offline.locator('#pendulumStart_p').click();
    for (const corner of [3,0,0,1,0,0,3]) await offline.locator('#pendulumTile'+corner+'_p').click();
    assert.match(await offline.locator('#pendulumStatus_p').innerText(),/Pendulum Coda complete/i);
    await offline.locator('#foldKeep_p').click();
    await offline.reload();
    await offline.locator('#foldPlay_p').click();
    assert.match(await offline.locator('#foldStatus_p').innerText(),/Swing 1.7 · Southeast/);
    assert.equal(await offline.locator('#foldFig_p [data-fold-panel]').count(),7);
    await offline.locator('#boxLoad_p').click();
    await offline.locator('#boxTrimStart_p').click();
    for (let n=0;n<4;n++) await offline.locator('#boxTrimEnd_p').click();
    for (const step of [2,3,2]) {
      await offline.locator('#boxCrank_p').click();
      assert((await offline.locator('#boxStatus_p').innerText()).includes('Played panel '+step+'/7 · Northwest'));
      assert((await offline.locator('#boxStatus_p').innerText()).includes('Loop 2–3.'));
    }
    await offline.locator('#boxDuet_p').click();
    await offline.locator('#dialStart_p').click();
    await offline.locator('#boxCrank_p').click();
    assert((await offline.locator('#boxStatus_p').innerText()).includes('Played lead 3/7 · Northwest + answer 2/7 · Northwest'));
    assert.equal(await offline.locator('#boxFig_p [data-box-panel="1"][data-answer="true"]').count(),1);
    for (let i=0;i<2;i++) await offline.locator('#boxCrank_p').click();
    assert.match(await offline.locator('#dialStatus_p').innerText(),/2\/3 captured/);
    await offline.locator('#boxReset_p').click();
    for (let i=0;i<4;i++) await offline.locator('#boxCrank_p').click();
    await offline.locator('#dialReplay_p').click();
    assert.match(await offline.locator('#dialStatus_p').innerText(),/Played Meet.*lead 4\/7.*answer 4\/7.*Next Cross/);
    await offline.locator('#dialReplay_p').click(); // Select Cross as the refrain.
    const phrase = ['Cross','Return','Cross','Meet','Cross'];
    for (const [i,motion] of phrase.entries()) {
      await offline.locator('#rondoPlay_p').click();
      assert((await offline.locator('#rondoStatus_p').innerText()).includes('Beat '+(i+1)+'/5 · '+motion+' ·'));
    }
    assert.match(await offline.locator('#rondoStatus_p').innerText(),/Phrase complete/);
    await offline.locator('#folioPrint_p').click();
    assert(await offline.locator('#folioPrint_p').isDisabled());
    for (let i=0;i<5;i++) await offline.locator('#rondoPlay_p').click();
    assert(await offline.locator('#folioPrint_p').isEnabled());
    await offline.locator('#dialReset_p').click();
    assert(await offline.locator('#folioPrint_p').isDisabled(),'Rearming clears the outstanding print');
    await offline.reload();
    for (const [i,motion] of phrase.entries()) {
      await offline.locator('#folioPlay_p').click();
      assert((await offline.locator('#folioStatus_p').innerText()).includes('Beat '+(i+1)+'/5 · '+motion+' ·'));
    }
    for (const motion of ['Cross','Return','Meet']) {
      await offline.locator('#soundcheckListen_p').click();
      await offline.locator('#soundcheck'+motion+'_p').click();
    }
    assert.match(await offline.locator('#soundcheckStatus_p').innerText(),/Soundcheck complete/i);
    await offline.locator('#repriseStart_p').click();
    for (const motion of ['Meet','Return','Cross']) await offline.locator('#reprise'+motion+'_p').click();
    assert.match(await offline.locator('#repriseStatus_p').innerText(),/Reprise complete/i);
    assert.equal(await offline.locator('#repriseFig_p [data-played="true"]').count(),3);
    for (const dir of ['Same','Higher','Lower']) {
      await offline.locator('#rdCall_p').click();
      await offline.locator('#rd'+dir+'_p').click();
    }
    assert.match(await offline.locator('#rdStatus_p').textContent(),/Duet complete/i);
    assert.equal(await offline.locator('#rdFig_p [data-phase="answered"]').count(),3);
    for (const dir of ['Same','Lower','Higher']) {
      await offline.locator('#diCall_p').click();
      await offline.locator('#di'+dir+'_p').click();
    }
    assert.match(await offline.locator('#diStatus_p').textContent(),/Inversion complete/i);
    assert.equal(await offline.locator('#diFig_p [data-phase="answered"]').count(),3);
    for (const role of ['Answer','Lead','Lead']) {
      await offline.locator('#cc'+role+'_p').click();
      await offline.locator('#ccReply_p').click();
    }
    assert.deepEqual(await offline.locator('#ccFig_p [data-phase="answered"]').evaluateAll(
      nodes=>nodes.map(n=>[n.dataset.curtainStamp,n.dataset.caller])),[['3','Answer'],['2','Lead'],['1','Lead']]);
    for (let beat=1; beat<=6; beat++) {
      await offline.locator('#rwPlay_p').click();
      assert.equal(await offline.locator('#rwFig_p [data-phase="played"]').count(),beat);
    }
    assert.match(await offline.locator('#rwStatus_p').textContent(),/rewind complete/i);
    await offline.locator('#pbKeep_p').click();
    assert(await offline.locator('#pbKeep_p').isDisabled());
    await offline.reload();
    for (let i=0;i<6;i++) {
      await offline.locator('#pbPlay_p').click();
      assert.equal(await offline.locator('#pbFig_p [data-phase=played]').count(),i+1);
    }
    assert.match(await offline.locator('#pbStatus_p').textContent(),/playbill complete/i);
    await offline.locator('#spotStart_p').click();
    await offline.locator('#spotAnswer_p').click();
    assert.match(await offline.locator('#spotStatus_p').textContent(),/try again/i);
    for (const voice of ['Lead','Answer','Answer']) await offline.locator('#spot'+voice+'_p').click();
    assert.match(await offline.locator('#spotStatus_p').textContent(),/spotlight complete/i);
    assert.equal(await offline.locator('#spotFig_p [data-phase=lit]').count(),3);
    assert.match(await offline.locator('#pbStatus_p').textContent(),/playbill complete/i);
    for (const [action,cue] of [['Prev',3],['Next',1],['Next',2]]) {
      await offline.locator('#marquee'+action+'_p').click();
      assert.equal(await offline.locator('#spotFig_p [data-marquee=selected]').getAttribute('data-spotlight-cue'),String(cue));
      assert.match(await offline.locator('#spotStatus_p').textContent(),new RegExp('Marquee.*Stamp '+cue,'i'));
    }
    assert.match(await offline.locator('#pbStatus_p').textContent(),/playbill complete/i);
    for (const action of ['medleyPin','medleyPin','marqueeNext','medleyPin']) await offline.locator('#'+action+'_p').click();
    assert(await offline.locator('#medleyPin_p').isDisabled());
    for (const [i,stamp] of [2,2,3,2].entries()) {
      await offline.locator('#medleyPlay_p').click();
      const playing=offline.locator('#medleyFig_p [data-now-playing=true]');
      assert.equal(await playing.getAttribute('data-medley-slot'),String(i%3+1));
      assert.equal(await playing.getAttribute('data-stamp'),String(stamp));
    }
    await offline.locator('#encoreStart_p').click();
    for (const [i,slot] of [3,2,1].entries()) {
      if (slot===2) await offline.locator('#marqueePrev_p').click();
      await offline.locator('#encoreSubmit_p').click();
      assert.equal(await offline.locator('#encoreFig_p [data-encore-slot="'+slot+'"]').getAttribute('data-phase'),'earned');
      assert.equal(await offline.locator('#encoreFig_p [data-phase=earned]').count(),i+1);
    }
    assert.match(await offline.locator('#encoreStatus_p').textContent(),/encore complete/i);
    await offline.locator('#roseKeep_p').click();
    for (const petal of [1,2,3,1]) {
      await offline.locator('#rosePlay_p').click();
      assert.equal(await offline.locator('#roseFig_p [data-playing=true]').getAttribute('data-petal'),String(petal));
    }
    await offline.locator('#roseRewind_p').click();
    assert.equal(await offline.locator('#roseFig_p [data-playing=true]').count(),0);
    await offline.locator('#roundStart_p').click();
    for (const petal of [2,3,1]) {
      await offline.locator('#roundEast_p').click();
      assert.equal(await offline.locator('#roundFig_p').getAttribute('data-current'),String(petal));
    }
    assert.match(await offline.locator('#roundStatus_p').textContent(),/Round complete/i);
    assert.equal(await offline.locator('#roundFig_p [data-traced=true]').count(),3);
    const cadenceInput = key => width === 390 ? offline.locator(key).tap() : offline.locator(key).press('Enter');
    await cadenceInput('#wcStart_p');
    for (let i=0;i<3;i++) {
      await cadenceInput('#wcArrival_p');
      assert(await offline.locator('#wcEcho_p').isDisabled());
      await cadenceInput('#wcDeparture_p');
      const captions=await offline.locator('#wcFig_p [data-cadence-voice] text:last-child').allTextContents();
      assert.equal(captions.length,2);
      await cadenceInput(captions[0]===captions[1]?'#wcEcho_p':'#wcHarmony_p');
    }
    assert.match(await offline.locator('#wcStatus_p').textContent(),/Cadence complete/i);
    for (const pick of ['Start','Arrival','Both','Departure']) await cadenceInput('#wt'+pick+'_p');
    for (const beat of [1,2,3,1]) {
      await cadenceInput('#wtPlay_p');
      assert.equal(await offline.locator('#wtFig_p').getAttribute('data-played'),String(beat));
    }
    console.log('PASS offline Wreath Trio at '+width+'px: recorded all three roles and played the complete looping score.');
    for (const pulse of [1,2,3,4,1]) {
      await offline.locator('#pcPlay_p').click();
      assert.equal(await offline.locator('#pcFig_g').getAttribute('data-played'),String(pulse));
    }
    for (const name of ['East','Echo','Lead','Echo','Lead','East','East','East','East','East'])
      await offline.locator('#cf'+name+'_p').click();
    assert.equal(await offline.locator('#cfFig_g').getAttribute('data-played'),'1');
    assert.match(await offline.locator('#cfStatus_p').textContent(),/Replayed pulse 1.*Echo.*Rest/);
    for (const pulse of [1,2,3,4,1]) {
      await offline.locator('#flipPlay_p').click();
      assert.equal(await offline.locator('#flipFig_g').getAttribute('data-played'),String(pulse));
    }
    for (const [step,lane] of ['East','West','West','East','West'].entries()) {
      await offline.locator('#weave'+lane+'_p').click();
      assert.equal(await offline.locator('#weaveFig_g').getAttribute('data-played'),String(step%4+1));
    }
    for (const pulse of [4,3,2,1,4]) {
      await offline.locator('#shuttlePlay_p').click();
      assert.equal(await offline.locator('#shuttleFig_g [data-phase="playing"]').getAttribute('data-source-pulse'),String(pulse));
    }
    for (const [pick,pulse] of [['First',1],['Last',4],['First',2],['Last',3]]) {
      await offline.locator('#sampler'+pick+'_p').click();
      assert.equal(await offline.locator('#samplerFig_g').getAttribute('data-last'),String(pulse));
    }
    assert.equal(await offline.locator('#samplerFig_g').getAttribute('data-low'),'1');
    assert.equal(await offline.locator('#samplerFig_g').getAttribute('data-high'),'4');
    await offline.locator('#traceLast_p').click();
    assert.equal(await offline.locator('#traceFig_g').getAttribute('data-played'),'0');
    for (const [step,end] of ['First','Last','First','First'].entries()) {
      await offline.locator('#trace'+end+'_p').click();
      assert.equal(await offline.locator('#traceFig_g').getAttribute('data-played'),String(step+1));
    }
    assert.equal(await offline.locator('#traceFig_g').getAttribute('data-target'),'1');
    await offline.locator('#rotationLeft_p').click();
    for (const slot of [4,1,2,3,4]) {
      await offline.locator('#rotationPlay_p').click();
      assert.equal(await offline.locator('#rotationFig_g').getAttribute('data-last'),String(slot));
    }
    await offline.locator('#keepsakePrint_p').click();
    const firstPulse = await offline.locator('#keepsakeFig_p [data-stitch="1"]').getAttribute('data-pulse');
    await offline.locator('#keepsakePlay_p').click();
    assert.equal(await offline.locator('#keepsakeFig_g [data-phase="last"]').getAttribute('data-pulse'),firstPulse);
    await offline.locator('#rotationRight_p').click();
    assert.equal(await offline.locator('#rotationFig_g').getAttribute('data-start'),'1');
    assert.equal(await offline.locator('#rotationFig_g').getAttribute('data-last'),'');
    await offline.reload();
    assert(await offline.locator('#rotationBoard_p').isHidden(), 'The dial session ended');
    await offline.locator('#keepsakePlay_p').click();
    assert.equal(await offline.locator('#keepsakeFig_p [data-phase="last"]').getAttribute('data-pulse'),firstPulse);
    await offline.locator('#signalListen_p').click();
    const signalRow = offline.locator('#signalFig_p [data-phase=current]');
    assert.equal(await signalRow.getAttribute('data-pulse'),firstPulse);
    const isRest = (await signalRow.textContent()).includes('Rest');
    await offline.locator(isRest?'#signalRest_p':'#signalNotes_p').click();
    assert.equal(await offline.locator('#signalFig_g [data-phase=matched]').count(),1);
    for(let i=1;i<4;i++) {
      await offline.locator('#signalListen_p').click();
      const cue=await signalRow.textContent();
      await offline.locator(cue.includes('Rest')?'#signalRest_p':'#signalNotes_p').click();
    }
    for(const part of ['Reply','Call','Reply','Reply','Call']) await offline.locator('#hocket'+part+'_p').click();
    assert.match(await offline.locator('#hocketStatus_g').textContent(),/Beat 5\/5.*Phrase complete/);
    for (const [end, beat] of [['Last',5],['First',1],['Last',4],['First',2],['Last',3]]) {
      await offline.locator('#spool'+end+'_p').click();
      assert((await offline.locator('#spoolStatus_g').textContent()).includes('Beat '+beat+' ·'));
    }
    assert.match(await offline.locator('#spoolStatus_p').textContent(), /Spool complete/);
    for (const [mode, cue] of [['Both',/Outer pair played: (?:Both|Unison), Pick 5 \S+ and Pick 3 \S+\.$/],
      ['Solo',/Inner pair played: Lead only, Pick 1 \S+\.$/],['Both',/Center played: Final, Pick 4 \S+\.$/]]) {
      await offline.locator('#scoda'+mode+'_p').click();
      assert.match(await offline.locator('#scodaStatus_g').textContent(), cue);
    }
    const offlineCards = await offline.locator('#scodaFig_g .scoda-card').evaluateAll(cards => cards.map(card =>
      [card.querySelector('.scoda-title').textContent, card.dataset.state, card.querySelector('.scoda-badge').textContent]));
    assert.deepEqual(offlineCards.map(card => card.slice(0, 2)), [['▶1. OUTER','active'],['✓2. INNER','done'],['✓3. CENTER','done']]);
    assert.deepEqual(offlineCards.map(card => card[2]), ['NEXT','LEAD 1×','FINAL 1×']);
    await offline.locator('#scodaFig_p .scoda-card[data-fold="2"]').click();
    assert.match(await offline.locator('#scodaStatus_g').textContent(), /^Center played: Final, Pick 4 \S+\.$/);
    assert.equal(await offline.locator('#scodaFig_g [aria-current=step]').getAttribute('data-fold'), '0');
    assert(await offline.locator('#unfoldBoard_p').isVisible(), 'Coda Unfold unlocks offline after the 3rd Spool Coda fold');
    for (const [mode, cue] of [['Flip',/^Center played: Single, Pick 4 \S+\.$/],
      ['Kept',/^Inner pair played: Kept, Lead only, Pick 1 \S+\.$/],
      ['Flip',/^Outer pair played: Flipped, Lead only, Pick 5 \S+\.$/]]) {
      await offline.locator('#unfold'+mode+'_p').click();
      assert.match(await offline.locator('#unfoldStatus_g').textContent(), cue);
    }
    const offlineUnfoldCards = await offline.locator('#unfoldFig_g .scoda-card').evaluateAll(cards => cards.map(card =>
      [card.querySelector('.scoda-title').textContent, card.dataset.state, card.querySelector('.scoda-badge').textContent]));
    assert.deepEqual(offlineUnfoldCards.map(card => card.slice(0, 2)), [['▶1. CENTER','active'],['✓2. INNER','done'],['✓3. OUTER','done']]);
    assert.deepEqual(offlineUnfoldCards.map(card => card[2]), ['CENTER 1×','LEAD 1×','LEAD 1×']);
    await offline.locator('#unfoldFig_p .scoda-card[data-step="1"]').click();
    assert.match(await offline.locator('#unfoldStatus_g').textContent(), /^Inner pair played: Kept, Lead only, Pick 1 \S+\.$/);
    assert.equal(await offline.locator('#unfoldFig_g [aria-current=step]').getAttribute('data-step'), '0');
    assert(await offline.locator('#echoBoard_p').isVisible(), 'Unfold Echo unlocks offline after the 3rd Coda Unfold step');
    for (const [dir, cue] of [['Backward',/^Center played: Backward, Single, Pick 4 \S+\.$/],
      ['Backward',/^Outer pair played: Backward, Lead only, Pick 5 \S+\.$/],
      ['Forward',/^Inner pair played: Forward, Lead only, Pick 1 \S+\.$/]]) {
      await offline.locator('#echo'+dir+'_p').click();
      assert.match(await offline.locator('#echoStatus_g').textContent(), cue);
    }
    const offlineEchoCards = await offline.locator('#echoFig_g .scoda-card').evaluateAll(cards => cards.map(card =>
      [card.querySelector('.scoda-title').textContent, card.dataset.state, card.querySelector('.scoda-badge').textContent]));
    assert.deepEqual(offlineEchoCards.map(card => card.slice(0, 2)), [['✓1. CENTER','done'],['✓2. INNER','done'],['▶3. OUTER','active']]);
    assert.deepEqual(offlineEchoCards.map(card => card[2]), ['CENTER 1×','LEAD 1×','LEAD 1×']);
    await offline.locator('#echoFig_p .scoda-card[data-step="1"]').click();
    assert.match(await offline.locator('#echoStatus_g').textContent(), /^Inner pair played: Forward, Lead only, Pick 1 \S+\.$/);
    assert.equal(await offline.locator('#echoFig_g [aria-current=step]').getAttribute('data-step'), '2');
    console.log('PASS offline Unfold Echo at '+width+'px: echoed Center -> Outer -> Inner across backward and forward wrap.');
    // Those three Echo taps (Center, Outer, Inner) unlocked Echo Cadence offline. Unfold played both pairs Solo.
    assert(await offline.locator('#cadenceBoard_p').isVisible(), 'Echo Cadence unlocks offline after three Echo taps');
    assert.equal(await offline.locator('#cadenceFig_g header span').textContent(), 'Walk · CENTER OUTER INNER');
    for (const [action, cue] of [['Accent',/^Beat 1 played: Center, Accent, Single, Pick 4 \S+\.$/],
      ['Kept',/^Beat 2 played: Outer pair, Kept, Lead only, Pick 5 \S+\.$/],
      ['Accent',/^Beat 3 played: Inner pair, Accent, (?:Both|Unison), Pick 1 \S+ and Pick 2 \S+\.$/]]) {
      await offline.locator('#cadence'+action+'_p').click();
      assert.match(await offline.locator('#cadenceStatus_g').textContent(), cue);
    }
    const offlineCadenceCards = await offline.locator('#cadenceFig_g .scoda-card').evaluateAll(cards => cards.map(card =>
      [card.querySelector('.scoda-title').textContent, card.dataset.state, card.querySelector('.scoda-badge').textContent]));
    assert.deepEqual(offlineCadenceCards.map(card => card.slice(0, 2)), [['▶1. CENTER','active'],['✓2. OUTER','done'],['✓3. INNER','done']]);
    assert.deepEqual(offlineCadenceCards.slice(0, 2).map(card => card[2]), ['CENTER 1×','LEAD 1×']);
    assert.match(offlineCadenceCards[2][2], /^(?:BOTH 2×|UNISON 1×)$/, 'The accented Solo pair shows both picks once played');
    await offline.locator('#cadenceFig_p .scoda-card[data-beat="2"]').click();
    assert.match(await offline.locator('#cadenceStatus_g').textContent(), /^Beat 3 played: Inner pair, Accent, /);
    assert.equal(await offline.locator('#cadenceFig_g [aria-current=step]').getAttribute('data-beat'), '0');
    console.log('PASS offline Echo Cadence at '+width+'px: replayed the Center -> Outer -> Inner walk with Kept and Accent.');
    // Finishing Echo Cadence beat 3 reversed that pass into Cadence Refrain: Inner (Accented Together), Outer (Solo), Center.
    assert(await offline.locator('#refrainBoard_p').isVisible(), 'Cadence Refrain unlocks offline after beat 3 of Echo Cadence');
    assert.equal(await offline.locator('#refrainFig_g header span').textContent(), 'Return · INNER OUTER CENTER');
    for (const [action, cue] of [['Hush',/^Beat 1 played: Inner pair, Hushed, Lead only, Pick 1 \S+\.$/],
      ['Kept',/^Beat 2 played: Outer pair, Kept, Lead only, Pick 5 \S+\.$/],
      ['Kept',/^Beat 3 played: Center, Kept, Single, Pick 4 \S+\.$/]]) {
      await offline.locator('#refrain'+action+'_p').click();
      assert.match(await offline.locator('#refrainStatus_g').textContent(), cue);
    }
    const offlineRefrainCards = await offline.locator('#refrainFig_g .scoda-card').evaluateAll(cards => cards.map(card =>
      [card.querySelector('.scoda-title').textContent, card.dataset.state, card.querySelector('.scoda-badge').textContent]));
    assert.deepEqual(offlineRefrainCards.map(card => card.slice(0, 2)), [['▶1. INNER','active'],['✓2. OUTER','done'],['✓3. CENTER','done']]);
    assert.deepEqual(offlineRefrainCards.slice(1).map(card => card[2]), ['LEAD 1×','CENTER 1×']);
    assert.match(offlineRefrainCards[0][2], /^(?:BOTH 2×|UNISON 1×)$/, 'Wrapped active beat 1 shows its unmutated recorded Together mode');
    await offline.locator('#refrainFig_p .scoda-card[data-slot="1"]').click();
    assert.match(await offline.locator('#refrainStatus_g').textContent(), /^Beat 2 played: Outer pair, Kept, /);
    assert.equal(await offline.locator('#refrainFig_g [aria-current=step]').getAttribute('data-slot'), '0');
    console.log('PASS offline Cadence Refrain at '+width+'px: returned Inner -> Outer -> Center with Hushed and Kept.');
    // Finishing Cadence Refrain beat 3 captured Inner (Solo/Hushed), Outer (Solo), Center into Refrain Pivot.
    assert(await offline.locator('#pivotBoard_p').isVisible(), 'Refrain Pivot unlocks offline after beat 3 of Cadence Refrain');
    assert.equal(await offline.locator('#pivotFig_g header span').textContent(), 'Pivot · INNER OUTER CENTER');
    for (const [action, cue] of [['Partner',/^Beat 1 played: Inner pair, Pivot, Partner only, Pick 2 \S+\.$/],
      ['Kept',/^Beat 2 played: Outer pair, Kept, Lead only, Pick 5 \S+\.$/],
      ['Partner',/^Beat 3 played: Center, Pivot, Single, Pick 4 \S+\.$/]]) {
      await offline.locator('#pivot'+action+'_p').click();
      assert.match(await offline.locator('#pivotStatus_g').textContent(), cue);
    }
    const offlinePivotCards = await offline.locator('#pivotFig_g .scoda-card').evaluateAll(cards => cards.map(card =>
      [card.querySelector('.scoda-title').textContent, card.dataset.state, card.querySelector('.scoda-badge').textContent,
       [...card.querySelectorAll('.scoda-node i')].map(i => i.textContent), card.querySelectorAll('.scoda-bridge').length]));
    assert.deepEqual(offlinePivotCards.map(card => card.slice(0, 3)),
      [['▶1. INNER','active','LEAD 1×'],['✓2. OUTER','done','LEAD 1×'],['✓3. CENTER','done','CENTER 1×']]);
    await offline.locator('#pivotPartner_p').click();
    const offlinePivotAfterPartner = await offline.locator('#pivotFig_g .scoda-card').first().evaluate(card => ({
      badge: card.querySelector('.scoda-badge').textContent,
      shapes: [...card.querySelectorAll('.scoda-node i')].map(i => i.textContent),
      bridges: card.querySelectorAll('.scoda-bridge').length
    }));
    assert.equal(offlinePivotAfterPartner.badge, 'PARTNER 1×', 'Offline Pivot beat 1 renders PARTNER 1×');
    assert.equal(offlinePivotAfterPartner.bridges, 0, 'Offline Pivot beat 1 hides the bridge');
    assert.deepEqual(offlinePivotAfterPartner.shapes, ['◇','●'], 'Offline Pivot beat 1 renders rest diamond on resting lead and filled dot on partner');
    await offline.locator('#pivotFig_p .scoda-card[data-slot="0"]').click();
    assert.match(await offline.locator('#pivotStatus_g').textContent(), /^Beat 1 played: Inner pair, Pivot, Partner only, Pick 2 /);
    assert.equal(await offline.locator('#pivotFig_g [aria-current=step]').getAttribute('data-slot'), '1');
    console.log('PASS offline Refrain Pivot at '+width+'px: captured Inner -> Outer -> Center and isolated Partner without mutating.');
    // Beat 3 of Pivot unlocked Pivot Mirror offline with [Inner PARTNER, Outer LEAD, Center].
    assert(await offline.locator('#mirrorBoard_p').isVisible(), 'Pivot Mirror unlocks offline after beat 3 of Refrain Pivot');
    assert.equal(await offline.locator('#mirrorFig_g header span').textContent(), 'Mirror · INNER OUTER CENTER');
    assert.equal(await offline.locator('#mirrorFig_g .scoda-card[data-slot="0"] .scoda-badge').textContent(), 'PARTNER 1×');
    for (const [action, cue] of [['Swap',/^Beat 1 played: Inner pair, Mirror, Lead only, Pick 1 \S+\.$/],
      ['Swap',/^Beat 2 played: Outer pair, Mirror, Partner only, Pick 3 \S+\.$/],
      ['Swap',/^Beat 3 played: Center, Mirror, Single, Pick 4 \S+\.$/]]) {
      await offline.locator('#mirror'+action+'_p').click();
      assert.match(await offline.locator('#mirrorStatus_g').textContent(), cue);
    }
    const offlineMirrorCards = await offline.locator('#mirrorFig_g .scoda-card').evaluateAll(cards => cards.map(card =>
      [card.querySelector('.scoda-title').textContent, card.dataset.state, card.querySelector('.scoda-badge').textContent]));
    assert.deepEqual(offlineMirrorCards.map(card => card.slice(0, 2)), [['▶1. INNER','active'],['✓2. OUTER','done'],['✓3. CENTER','done']]);
    assert.deepEqual(offlineMirrorCards.map(card => card[2]), ['PARTNER 1×','PARTNER 1×','CENTER 1×']);
    await offline.locator('#mirrorFig_p .scoda-card[data-slot="1"]').click();
    assert.match(await offline.locator('#mirrorStatus_g').textContent(), /^Beat 2 played: Outer pair, Mirror, Partner only, Pick 3 /);
    assert.equal(await offline.locator('#mirrorFig_g [aria-current=step]').getAttribute('data-slot'), '0');
    console.log('PASS offline Pivot Mirror at '+width+'px: captured 3-state voices and mirrored Lead <-> Partner without mutating.');
    // Beat 3 of Mirror unlocked Mirror Bloom offline with reversed [Center LEAD, Outer PARTNER, Center LEAD].
    assert(await offline.locator('#bloomBoard_p').isVisible(), 'Mirror Bloom unlocks offline after beat 3 of Pivot Mirror');
    assert.equal(await offline.locator('#bloomFig_g header span').textContent(), 'Bloom · CENTER OUTER INNER');
    assert.equal(await offline.locator('#bloomFig_g .scoda-card[data-slot="1"] .scoda-badge').textContent(), 'PARTNER 1×');
    for (const [action, cue] of [['Cycle',/^Beat 1 played: Center, Bloom, Single, Pick 4 \S+\.$/],
      ['Cycle',/^Beat 2 played: Outer pair, Bloom, Lead only, Pick 5 \S+\.$/],
      ['Cycle',/^Beat 3 played: Inner pair, Bloom, Both, Pick 1 \S+ and Pick 2 \S+\.$/]]) {
      await offline.locator('#bloom'+action+'_p').click();
      assert.match(await offline.locator('#bloomStatus_g').textContent(), cue);
    }
    const offlineBloomCards = await offline.locator('#bloomFig_g .scoda-card').evaluateAll(cards => cards.map(card =>
      [card.querySelector('.scoda-title').textContent, card.dataset.state, card.querySelector('.scoda-badge').textContent]));
    assert.deepEqual(offlineBloomCards.map(card => card.slice(0, 2)), [['▶1. CENTER','active'],['✓2. OUTER','done'],['✓3. INNER','done']]);
    assert.deepEqual(offlineBloomCards.map(card => card[2]), ['CENTER 1×','LEAD 1×','BOTH 2×']);
    await offline.locator('#bloomFig_p .scoda-card[data-slot="1"]').click();
    assert.match(await offline.locator('#bloomStatus_g').textContent(), /^Beat 2 played: Outer pair, Bloom, Lead only, Pick 5 /);
    assert.equal(await offline.locator('#bloomFig_g [aria-current=step]').getAttribute('data-slot'), '0');
    await offline.locator('#bloomKept_p').click();
    await offline.locator('#bloomKept_p').click();
    assert.match(await offline.locator('#bloomStatus_g').textContent(), /^Beat 2 played: Outer pair, Kept, Partner only, Pick 3 \S+\.$/);
    console.log('PASS offline Mirror Bloom at '+width+'px: captured reversed 3-state voices and cycled Lead -> Both -> Partner without mutating.');
    // Beat 3 of Bloom at line 5385 unlocked Bloom Spiral offline with rotated [Outer LEAD, Inner BOTH, Center LEAD].
    assert(await offline.locator('#spiralBoard_p').isVisible(), 'Bloom Spiral unlocks offline after beat 3 of Mirror Bloom');
    assert.equal(await offline.locator('#spiralFig_g header span').textContent(), 'Spiral · OUTER INNER CENTER');
    assert.equal(await offline.locator('#spiralFig_g .scoda-card[data-slot="1"] .scoda-badge').textContent(), 'BOTH 2×');
    for (const [action, cue] of [['Cycle',/^Beat 1 played: Outer pair, Spiral, Partner only, Pick 3 \S+\.$/],
      ['Cycle',/^Beat 2 played: Inner pair, Spiral, Lead only, Pick 1 \S+\.$/],
      ['Cycle',/^Beat 3 played: Center, Spiral, Single, Pick 4 \S+\.$/]]) {
      await offline.locator('#spiral'+action+'_p').click();
      assert.match(await offline.locator('#spiralStatus_g').textContent(), cue);
    }
    const offlineSpiralCards = await offline.locator('#spiralFig_g .scoda-card').evaluateAll(cards => cards.map(card =>
      [card.querySelector('.scoda-title').textContent, card.dataset.state, card.querySelector('.scoda-badge').textContent]));
    assert.deepEqual(offlineSpiralCards.map(card => card.slice(0, 2)), [['▶1. OUTER','active'],['✓2. INNER','done'],['✓3. CENTER','done']]);
    assert.deepEqual(offlineSpiralCards.map(card => card[2]), ['LEAD 1×','LEAD 1×','CENTER 1×']);
    await offline.locator('#spiralFig_p .scoda-card[data-slot="1"]').click();
    assert.match(await offline.locator('#spiralStatus_g').textContent(), /^Beat 2 played: Inner pair, Spiral, Lead only, Pick 1 /);
    assert.equal(await offline.locator('#spiralFig_g [aria-current=step]').getAttribute('data-slot'), '0');
    await offline.locator('#spiralKept_p').click();
    assert.match(await offline.locator('#spiralStatus_g').textContent(), /^Beat 1 played: Outer pair, Kept, Lead only, Pick 5 \S+\.$/);
    // Finish Beat 3 of Mirror Bloom offline (`Inner LEAD`) -> captures rotated Spiral [Outer PARTNER, Inner LEAD, Center] and tests PARTNER -> BOTH offline!
    await offline.locator('#bloomKept_p').click();
    await offline.locator('#spiralCycle_p').click();
    assert.match(await offline.locator('#spiralStatus_g').textContent(), /^Beat 1 played: Outer pair, Spiral, Both, Pick 5 \S+ and Pick 3 \S+\.$/);
    console.log('PASS offline Bloom Spiral at '+width+'px: captured rotated 3-state voices and cycled Lead -> Partner -> Both without mutating.');
    // Beat 3 of Bloom Spiral offline unlocked Spiral Crest with backward-rotated [Center LEAD, Outer PARTNER, Inner LEAD].
    assert(await offline.locator('#crestBoard_p').isVisible(), 'Spiral Crest unlocks offline after beat 3 of Bloom Spiral');
    assert.equal(await offline.locator('#crestFig_g header span').textContent(), 'Crest · CENTER OUTER INNER');
    assert.equal(await offline.locator('#crestFig_g .scoda-card[data-slot="1"] .scoda-badge').textContent(), 'PARTNER 1×');
    for (const [action, cue] of [['Cycle',/^Beat 1 played: Center, Crest, Single, Pick 4 \S+\.$/],
      ['Cycle',/^Beat 2 played: Outer pair, Crest, Both, Pick 5 \S+ and Pick 3 \S+\.$/],
      ['Cycle',/^Beat 3 played: Inner pair, Crest, Both, Pick 1 \S+ and Pick 2 \S+\.$/]]) {
      await offline.locator('#crest'+action+'_p').click();
      assert.match(await offline.locator('#crestStatus_g').textContent(), cue);
    }
    await offline.locator('#crestKept_p').click();
    await offline.locator('#crestKept_p').click();
    assert.match(await offline.locator('#crestStatus_g').textContent(), /^Beat 2 played: Outer pair, Kept, Partner only, Pick 3 \S+\.$/);
    console.log('PASS offline Spiral Crest at '+width+'px: captured backward-rotated 3-state voices and lifted single voices to Both without mutating.');
    // Beat 3 of Spiral Crest offline unlocked Crest Tide with opening pair swapped [Outer BOTH, Center LEAD, Inner BOTH]; two partial Crest beats retained it.
    assert(await offline.locator('#tideBoard_p').isVisible(), 'Crest Tide unlocks offline after beat 3 of Spiral Crest');
    assert.equal(await offline.locator('#tideFig_g header span').textContent(), 'Tide · OUTER CENTER INNER');
    assert.deepEqual(await offline.locator('#tideFig_g .scoda-card .scoda-badge').allTextContents(), ['BOTH 2×','CENTER 1×','BOTH 2×']);
    for (const [action, cue] of [['Cycle',/^Beat 1 played: Outer pair, Tide, Partner only, Pick 3 \S+\.$/],
      ['Cycle',/^Beat 2 played: Center, Tide, Single, Pick 4 \S+\.$/],
      ['Cycle',/^Beat 3 played: Inner pair, Tide, Partner only, Pick 2 \S+\.$/]]) {
      await offline.locator('#tide'+action+'_p').click();
      assert.match(await offline.locator('#tideStatus_g').textContent(), cue);
    }
    await offline.locator('#tideKept_p').click();
    assert.match(await offline.locator('#tideStatus_g').textContent(), /^Beat 1 played: Outer pair, Kept, Both, Pick 5 \S+ and Pick 3 \S+\.$/);
    await offline.locator('#tideFig_p .scoda-card[data-slot="2"]').click();
    assert.match(await offline.locator('#tideStatus_g').textContent(), /^Beat 3 upcoming: Inner pair, Both, kept or tide, Pick 1 Rest and Pick 2 /);
    assert.equal(await offline.locator('#tideFig_g [aria-current=step]').getAttribute('data-slot'), '1');
    // Finish the pending Crest pass [Center LEAD, Outer PARTNER] with a Kept Inner LEAD -> replaces Tide with [Outer PARTNER, Center, Inner LEAD].
    await offline.locator('#crestKept_p').click();
    assert.match(await offline.locator('#crestStatus_g').textContent(), /^Beat 3 played: Inner pair, Kept, Lead only, Pick 1 \S+\.$/);
    assert.equal(await offline.locator('#tideStatus_g').textContent(), 'Beat 1 ready. Play tide or tide voice.');
    assert.equal(await offline.locator('#tideFig_g [aria-current=step]').getAttribute('data-slot'), '0');
    assert.equal(await offline.locator('#tideFig_g header span').textContent(), 'Tide · OUTER CENTER INNER');
    assert.deepEqual(await offline.locator('#tideFig_g .scoda-card .scoda-badge').allTextContents(), ['PARTNER 1×','CENTER 1×','LEAD 1×']);
    for (const [action, cue] of [['Cycle',/^Beat 1 played: Outer pair, Tide, Both, Pick 5 \S+ and Pick 3 \S+\.$/],
      ['Kept',/^Beat 2 played: Center, Kept, Single, Pick 4 \S+\.$/],
      ['Cycle',/^Beat 3 played: Inner pair, Tide, Both, Pick 1 \S+ and Pick 2 \S+\.$/],
      ['Kept',/^Beat 1 played: Outer pair, Kept, Partner only, Pick 3 \S+\.$/]]) {
      await offline.locator('#tide'+action+'_p').click();
      assert.match(await offline.locator('#tideStatus_g').textContent(), cue);
    }
    console.log('PASS offline Crest Tide at '+width+'px: captured opening-pair swapped 3-state voices, ebbed Both to Partner, kept Center single, swelled Partner and Lead to Both after a replacement Crest pass, and kept Partner without mutating.');
    console.log('PASS offline Coda Unfold at '+width+'px: unfolded Center -> Inner -> Outer with kept and flipped modes.');
    console.log('PASS offline Spool Coda at '+width+'px: folded the actual last-first picks, then played the center once.');
    console.log('PASS Hocket Spool offline: consumed all five beats from both ends.');

    console.log('PASS offline Signal Hocket at '+width+'px: pass, overlap and drain four printed stitches.');
    await offline.reload();
    assert.equal(await offline.locator('#signalFig_p [data-phase=matched]').count(),0);
    assert(await offline.locator('#signalNotes_p').isDisabled());
    console.log('PASS offline Stitch Signals at '+width+'px: identify a printed stitch, reload and start a fresh round.');
    const rosetteBefore = await offline.evaluate(() => {
      const key = 'infinitycraft.field-guide.v1';
      const saved = JSON.parse(localStorage.getItem(key));
      const stitch = saved.ribbonKeepsake.stitches.find(s => s.pulse === 2);
      stitch.tones = [];
      localStorage.setItem(key, JSON.stringify(saved));
      return saved.rosette;
    });
    await offline.reload();
    assert(await offline.locator('#keepsakeBoard_p').isHidden(), 'A false rest invalidates the print on reload');
    assert.deepEqual(await offline.evaluate(() => JSON.parse(localStorage.getItem('infinitycraft.field-guide.v1')).rosette), rosetteBefore);
    console.log('PASS offline Ribbon Keepsake at '+width+'px: printed, played, and replayed after reload.');
    console.log('PASS offline Ribbon Rotation at '+width+'px: turn, wrap, original source order, silent reset.');
    console.log('PASS offline Sampler Ribbon at '+width+'px: silent retry, four saved pulses, loop.');
    console.log('PASS offline Shuttle Sampler at '+width+'px: opposite ends, singleton, immediate refill.');
    console.log('PASS offline Shuttle Return at '+width+'px: walked the four recorded lanes in reverse and wrapped.');
    console.log('PASS offline Flip Weave at '+width+'px: crossed both ways at the current pulse and wrapped.');
    console.log('PASS offline Cutoff Flip at '+width+'px: all four complementary voices and wrap.');
    console.log('PASS offline Canon Cutoff at '+width+'px: kept and replayed a mixed take with two rests and a fifth-pulse wrap.');
    console.log('PASS offline Petal Canon at '+width+'px: played all four pulses and looped to the lead.');
    console.log('PASS offline Wreath Cadence at '+width+'px: heard and classified all three edges from the cached Field Guide.');
    console.log('PASS offline Rosette Round: seated a saved rosette and closed its three-petal loop without networking.');
    console.log('PASS offline Encore Rosette: kept a complete encore and played its three petals in reverse slot order.');
    console.log('PASS offline Medley Encore: submitted three stamps in reverse slot order including a repeated stamp.');
    console.log('PASS offline Marquee Medley: pin repeated stamps, loop a three-slot medley and identify the played slot without a network.');
    console.log('PASS offline Spotlight Marquee: cached the new artwork and browsed the three lamps in both directions from the saved print.');
    console.log('PASS offline Playbill Spotlight: lit all three cues from the saved print after reloading.');
    console.log('PASS offline Rewind Playbill: kept the score, reloaded and played all six printed panels.');
    console.log('PASS offline Curtain Rewind: all six recorded panels played backwards one tap at a time.');
    console.log('PASS offline Duet Curtain Call: performed Answer, Lead, Lead across stamps 3, 2, 1 while disconnected.');
    console.log('PASS offline Duet Inversion: the answer called and the lead replied Same, Lower, Higher with networking disabled.');
    console.log('PASS offline Reprise Duet: heard three calls and answered Same, Higher, Lower while disconnected.');
    await offline.reload();
    assert(await offline.locator('#wtBoard_p').isHidden(),'Reload clears the offline arrangement');
    assert(await offline.locator('#wcBoard_p').isHidden(),'Reload clears the offline cadence');
    assert(await offline.locator('#roundEast_p').isDisabled(),'Reload clears the offline round');
    assert(await offline.locator('#roundStart_p').isEnabled());
    assert(await offline.locator('#encoreBoard_p').isHidden(),'Reload clears the encore performance');
    await offline.locator('#rosePlay_p').click();
    assert.match(await offline.locator('#roseStatus_p').textContent(),/Played petal 1\/3.*Slot 3/i);
    assert(await offline.locator('#medleyBoard_p').isHidden(),'Reload requires a fresh stage before playing the medley');
    assert(await offline.locator('#repriseBoard_p').isHidden());
    console.log('PASS offline Soundcheck Reprise: earned the three proof stamps and performed Meet, Return, Cross without networking.');
    assert(await offline.locator('#soundcheckCross_p').isDisabled());
    assert.equal(await offline.locator('#soundcheckFig_p [data-earned="true"]').count(),0);
    console.log('PASS offline Folio Soundcheck: listened to all three printed pairs and earned the proof offline; reload reopened the saved folio with a fresh soundcheck.');
    console.log('PASS offline Rondo Folio: printed a finished Cross, discarded the next claim on rearm, reloaded and played five stored beats with networking disabled.');
    assert(await offline.locator('#rondoBoard_p').isHidden(),'Rearming discards the recital and the rondo');
    console.log('PASS offline Dial Rondo: auditioned Cross, conducted five captured pairs through the installed shortcut and rearmed the dial with networking disabled.');
    console.log('PASS offline Escapement Dial: captured Return, Cross and Meet, then replayed the stored Meet from the installed shortcut with networking disabled.');
    console.log('PASS offline Clockwork Duet: two distinct combs wrapped a repeated-corner range with networking disabled.');
    console.log('PASS offline Scorefold Music Box: loaded the saved fold and cranked the trimmed loop through wraparound with networking disabled.');
    console.log('PASS offline Coda Scorefold: folded, reloaded and replayed the saved score with networking disabled.');
    console.log('PASS offline Pendulum Coda: seven tile taps completed the return from the installed shortcut.');
    console.log('PASS offline Mosaic Melody: composed and replayed a four-tile phrase.');
    console.log('PASS Shadow Mosaic cast and solved offline from the installed shortcut.');
    console.log('PASS offline Hearth Window from the kept postcard.');
    console.log('PASS offline Hearth Postcard: stamp, reload and play from the installed shortcut.');
    console.log('PASS Homeward Lights completed offline from the PWA shortcut.');
    console.log('PASS offline Waypoint: the folded Tide chart resolves two west.');
    console.log('PASS Lantern Compass offline: completed four relative turns from the installed shortcut.');
    console.log('PASS offline canon: all four lanterns lit.');
    console.log('PASS offline: Chrome navigated to the shared homepage and manifest shortcut with networking disabled, received the guide from its service worker and played the sample.');
  } finally { await context.close(); }
}


(async () => {
  const arg = process.argv[2];
  if (!arg) throw Error('Pass a Field Guide URL or standalone file');
  const url = new URL(/^https?:/.test(arg) ? arg : pathToFileURL(resolve(arg)).href);
  url.searchParams.set('play','countermelody');
  url.hash='pairs';
  const flipOnly = process.argv.includes('--cutoff-flip') || process.argv.includes('--flip-weave') || process.argv.includes('--shuttle-return') || process.argv.includes('--shuttle-sampler') || process.argv.includes('--sampler-ribbon') || process.argv.includes('--ribbon-rotation') || process.argv.includes('--ribbon-keepsake') || process.argv.includes('--stitch-signals') || process.argv.includes('--signal-hocket') || process.argv.includes('--hocket-spool') || process.argv.includes('--spool-coda') || process.argv.includes('--coda-unfold') || process.argv.includes('--unfold-echo') || process.argv.includes('--echo-cadence') || process.argv.includes('--cadence-refrain') || process.argv.includes('--refrain-pivot') || process.argv.includes('--pivot-mirror') || process.argv.includes('--mirror-bloom') || process.argv.includes('--bloom-spiral') || process.argv.includes('--spiral-crest') || process.argv.includes('--crest-tide');
  const browser = process.env.GUIDE_BROWSER === 'webkit' ? await webkit.launch()
    : await chromium.launch({executablePath:process.env.CHROME_BIN});
  try {
    if ((!flipOnly || ((process.argv.includes('--coda-unfold') || process.argv.includes('--unfold-echo') || process.argv.includes('--echo-cadence') || process.argv.includes('--cadence-refrain') || process.argv.includes('--refrain-pivot') || process.argv.includes('--pivot-mirror') || process.argv.includes('--mirror-bloom') || process.argv.includes('--bloom-spiral') || process.argv.includes('--spiral-crest') || process.argv.includes('--crest-tide')) && process.env.GUIDE_BROWSER !== 'webkit')) && url.protocol !== 'file:') {
      for (const width of [390,1280]) await offlineShortcut(browser,url.origin,width);
    }
    for (const touch of [false,true]) await play(browser,url.href,touch,flipOnly);
    console.log('PASS Crest Tide: 3rd-crest-beat opening-pair swap unlock, 3-state voices, Kept vs Tide Lead/Partner -> Both and Both -> Partner ebb, unison, rest, button/card focus preservation, mid-pass non-leak, guest isolation, replacement and clearing.');
    console.log('PASS Spiral Crest: 3rd-spiral-beat backward-rotated unlock, 3-state voices, Kept vs Crest Lead/Partner -> Both and Both -> Lead lift, guest isolation, replacement and clearing.');
    console.log('PASS Bloom Spiral: 3rd-bloom-beat rotated unlock, 3-state voices, Kept vs Spiral Lead -> Partner -> Both cycle, DOM/focus preservation, mid-pass non-leak, replacement and clearing.');
    console.log('PASS Mirror Bloom: 3rd-mirror-beat reverse unlock, 3-state voices, Kept vs Bloom Lead -> Both -> Partner cycle, DOM/focus preservation, mid-pass non-leak, replacement and clearing.');
    console.log('PASS Pivot Mirror: 3rd-pivot-beat unlock, 3-state voices, Kept vs Mirror Lead <-> Partner swap and Both symmetry, DOM/focus preservation, mid-pass non-leak, replacement and clearing.');
    console.log('PASS Refrain Pivot: 3rd-refrain-beat unlock, per-beat modes, Kept vs Pivot partner isolation, DOM/focus preservation, mid-pass non-leak, replacement and clearing.');
    console.log('PASS Cadence Refrain: 3rd-cadence-beat reverse unlock, per-beat modes, Kept vs Hush, DOM/focus preservation, mid-pass non-leak, replacement and clearing.');
    console.log('PASS Echo Cadence: 3-tap walk unlock, non-linear steps, Kept vs Accent, retention, walk reset on Echo replacement, 3-tap replacement and clearing.');
    console.log('PASS Unfold Echo: 3rd-step unlock, forward/backward wrap, recorded modes, unison, rest, card reading, retention, replacement and clearing.');
    console.log('PASS Coda Unfold: 3rd-fold unlock, Center -> Inner -> Outer kept/flipped, unison, rest, card reading, retention, replacement and clearing.');
    console.log('PASS Spool Coda: five picks unlock three folds, solo and together use original tones, center plays once, refill retains the old score and a replacement clears it.');
    console.log('PASS Hocket Spool: five recorded beats, either endpoint, simultaneous pitches, rest, final singleton, refill, partial retention and replacement.');
    console.log('PASS Signal Hocket: four routed stitches, delayed or silent ending, shared pitches and private reader, keyboard and muted touch.');
    console.log('PASS Stitch Signals: listen gate, exact chord and rest, retries, shared cues, four matches, replay and separate portable reader.');
    console.log('PASS Ribbon Keepsake: earned print, retry after storage failure, recorded order, independent playback and rewind, rest, chord, parent replacement.');
    console.log('PASS Ribbon Rotation: gate at fourth correct trace, wrap both ways from chosen start, silent midphrase reset, original notes/rests, independent replay, retrace and replacement.');
    console.log('PASS Sampler Ribbon: actual pick order, silent retries, note identity, correct rests, either singleton button, replay from both ends, snapshot retention and replacement.');
    console.log('PASS Shuttle Sampler: gate at fourth return pulse, low/high picks, singleton, rest/chord identity, immediate refill, partial-lap retention, replacement and fresh unlock.');
    console.log('PASS Shuttle Return: gate at fourth tap, remembered lanes in reverse order, silent rests, wrap, partial-lap retention, completed replacement, shared panels and reset.');
    console.log('PASS Flip Weave: both four-pulse patterns, mixed west/east across wrap, both panels, real source chords and rests, independent cursors, fresh take and reset.');
    console.log('PASS Cutoff Flip: four-replay unlock, opposite original pitches, silent rests, independent wrap, reset and focused keyboard continuation; desktop and muted touch.');
    if (flipOnly) return;
    console.log('PASS Canon Cutoff: four pulse choices, original solo pitches, intentional silent rests, cue, wrap, independent cursors, fresh take and reset on keyboard and muted touch.');
    console.log('PASS Petal Canon: gated by a complete trio replay, solo lead and echo, deduplicated two-voice chords, independent cursors, looping score and reset on keyboard and muted touch.');
    console.log('PASS Wreath Trio: three chosen beats, directed petals in both lap directions, simultaneous deduplicated union, looping playback, keyboard, muted touch, accessible score and reset boundaries.');
    console.log('PASS Wreath Cadence: closed laps both ways, separate and reversed auditions, gated guesses, silent retries, source pitch unions, visible pitch labels, replacement, reset and reload on keyboard and muted touch.');
    console.log('PASS Rosette Round: shared original chords, deduplicated overlap, both directions, off-center laps, wrap and reversal, silent reset, keyboard, muted touch, portability, replacement rollback and reload.');
    console.log('PASS Encore Rosette: earned and replaced repeated stamps, original reverse chords, portable wraps and silent rewind, failed-save rollback, independent storage, reload, malformed pin isolation and mirrored keyboard/muted touch.');
    console.log('PASS Medley Encore: late unlock, reverse slots, repeated stamps, silent retry, original chords, independent forward playback and browsing, restart, saved-print replacement, shared keyboard and muted touch.');
    console.log('PASS Marquee Medley: earned pins, original polyphonic chords, repeated slots and loop, shared panels, reader and browsing independence, failed and successful replacement, restart, muted touch and keyboard.');
    console.log('PASS Spotlight Marquee: wraps both ways across the three winning stamps, plays the original chord at one onset, parks the reader, frames one lamp, and resets on replacement or restart. Tested mirrored keyboard, muted touch and reload.');
    console.log('PASS Playbill Spotlight: exact printed chords and roles, silent retry and cue check, three distinct lamps, mirrored keyboard and muted touch, replay, reader independence, replacement and reload.');
    console.log('PASS Rewind Playbill: six recorded pitch groups, seventh-tap print entitlement, independent reader, silent rewind, replacement, failed save, reload, invalid source/print, keyboard and muted touch.');
    console.log('PASS Curtain Rewind: all eight three-stamp arrangements reproduce their six recorded panels in reverse, separate audio onsets, repeated voices and unison, seventh-tap replay, mirrored keyboard/muted touch cues, folio independence and resets.');
    console.log('PASS Duet Curtain Call: chosen role and reply play separate original panels, repeated roles, silence while waiting, keyboard, muted unison, mirrored arrangements, paper playback, replay and parent resets.');
    console.log('PASS Duet Inversion: two refrains, original answer calls and lead replies, panel comparisons, separate pitch sets, silent retry, reader independence, replay, reset, reload and muted touch.');
    console.log('PASS Reprise Duet: isolated lead and answer pitch sets, panel-number comparisons, silent misses, repeat calls, replay, saved reader, reset and reload, muted unison, keyboard and touch.');
    console.log('PASS Soundcheck Reprise: performed two printed refrains in reverse proof order, traced original numbered chords and shared onsets, silent misses and resets, independent paper cursor, new print, reload, all-unison, keyboard and muted touch.');
    console.log('PASS Folio Soundcheck: original pitches at one onset, numbered all-unison clues and blind stamps, silent retry and reset, separate folio cursor, replacement and reload, keyboard and muted touch.');
    console.log('PASS Rondo Folio: one print per completed phrase, latest complete snapshot, retry after failed save, original captured pitches at one onset, shared keyboard and muted touch play, silent rewind, replacement, reload and malformed stored data.');
    console.log('PASS Dial Rondo: all three five-beat refrains, original pitches at one onset, default and latched auditions, independent cursors, solo pause, silent rewind, shared panels, keyboard and muted touch.');
    console.log('PASS Escapement Dial: numbered first captures, continuity guards, singleton, measured original-pitch replay at one onset, independent wrapping, two synchronized panels, replacement, reload, keyboard and muted touch.');
    console.log('PASS Clockwork Duet: silent coupling, asymmetric mirrored panels, one-onset harmony, repeated-corner deduplication, numbered Meet, singleton, trim, restore, rollback, reload, keyboard and muted touch.');
    console.log('PASS Scorefold Music Box: silent load, trims, original pitches, repeated numbered corners, shared controls, trimmed and single-panel loops, reset, recomposition, failed replacement, reload, keyboard and muted touch.');
    console.log('PASS Coda Scorefold: earned once, seven visual cues, duplicate corners, audible chord sequence and wrap, quiet turn, muted touch, rollback and retry, independent recast and reload, malformed score rejection.');
    console.log('PASS Pendulum Coda: seven reflected pulses, repeated tiles, unison tile identity, silent miss and restart, shared progress, melody playback, clear and recast, keyboard and muted touch.');
    console.log('PASS Mosaic Melody: both reflected scores, repeated tiles, mixed chords and unison, pitch order, wrap, shared score, clear, recast and muted touch.');
    console.log('PASS Shadow Mosaic: Dawn and Dusk tile geometry, mixed and unison scores, silent retry, actual pitches, mirrored art, panel handoff, reset and muted touch.');
    console.log('PASS Hearth Window: mixed and unison cards, silent retry, pitch order, four lit panes, panel handoff, replay, reload and muted touch.');
    console.log('PASS Hearth Postcard: earned stamp, once per walk, four original pulses and wrap, silent view, shared panels, storage rollback, replacement, reload and muted touch.');
    console.log('PASS Homeward Lights: both routes returned to the desk, reverse pulse frequencies, private kept strip, silent retries, shared lamp count, upstream reset and muted touch.');
    console.log('PASS Lantern Waypoint: four player-paced bearings, folded map, silent seal, replay, both panels, west and center endpoints, mute and parent reset.');
    console.log('PASS Lantern Compass: mixed turns, full-unison circuit, silent retry, played pitches, shared panels, four traces, restart, kept strip and muted touch.');
    console.log('PASS Canon Lanterns: delayed entry, distinct pitches and simultaneous onset, same-pitch overlap, full unison, silent misses, muted touch, private kept strip, both panels, lamp counts and restart.');
    console.log('PASS Strip Countermelody: fresh sample, silent retry, swapped pitches, simultaneous chord, shared progress, completed notation, unison, restart, kept-strip preservation, reload and muted touch.');
  } finally { await browser.close(); }
})().catch(e=>{console.error(e);process.exitCode=1;});
