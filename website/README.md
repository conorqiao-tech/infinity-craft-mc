# Infinity Armor Hub website source

This is the static guide used at [Infinity Armor Hub](https://infinity-armor-hub.vercel.app/). It explains the shared Java + Bedrock server, game modes, rewards, and joining. Vercel hosts this website; the host Mac runs the Minecraft world and its private control panel.

Edit `catalogue.json`, `site-template.html`, `dist/style.css`, and `dist/app.js`. Regenerate the HTML with:

```sh
python3 build_site.py
python3 -m http.server 8765 --bind 127.0.0.1 --directory dist
```

Open `http://127.0.0.1:8765/` locally to preview. The build writes `dist/index.html`, which is intentionally untracked here. Release ZIPs and guide downloads must be produced and checked separately before deploying the complete `dist` folder to the `qiaokans-projects/infinityhub` Vercel project; `dist/downloads` is excluded from Git because it contains generated archives. The artwork in `dist/assets` comes from the supplied Infinity Armor textures. Do not put current tunnel addresses, owner-panel links, or private settings into the static site.

The installable guide uses the same origin and starts at the hub homepage. Postcard Pairs, Postcard Circuit, Circuit Conductor, the two-voice Counterpoint challenge, Chord Seal playback, Seal Cipher, Cipher Refrain, Refrain Cadence, Cadence Pennant, Pennant Fanfare, Pennant Chorus, Chorus Baton, Infinity Loop, Loop Inlay, Inlay Prism, Prism Crossing, Lantern Walk, Star Survey, Midpoint Beacon, Beacon Relay, Ribbon Return, Star Lens, Star Trace, Skyprint, Sky Dial, Star Orbit, and Orbit Echo at `/field-guide/#pairs` and Coda Studio at `/field-guide/#studio` are available in the hosted Field Guide. The website edition builds on the private Claude Field Guide and lives in `dist/field-guide/index.html`. The build versions the guide worker from the offline shell’s bytes. Generated release downloads stay outside the offline cache.

The Workspace link opens `/workspace/` on the same site. Visitors supply their own OpenAI API key and can submit one selected UTF-8 text file per request. The app sends it to GPT-6 Luna through `/api/workspace`, holds no local or server history, and lets the visitor review and download a proposed copy. The key, prompt and selected text are processed by Vercel and OpenAI. Deploy the website project root with `dist/`, `api/`, `package.json` and `vercel.json` together so the API is available. Run `npm test` from `website/` for the mocked API checks.

To check Counterpoint against a running build, make Playwright available to Node and run `node website/qa/counterpoint.cjs <site-origin>` from the repository root. Set `CHROME_BIN` to use an installed Chrome executable. The test plays all six routes by keyboard with sound on and off and checks the timing and pitches of the live and stamped phrases. It also checks seal playback after a circuit change and reload, repeated notes, and rejection of unknown saved formats.

Use the same browser setup with `node website/qa/seal-cipher.cjs <site-origin>` to check the missing-instrument game, including repeated pitches, duplicate guesses and seal playback independence. The same check performs the three missing voices in both directions and verifies the solo pitches, silent hints and final triad. After each refrain it tries every solo knot, rejects both pairs containing the soloist, checks the simultaneous answering duet, and plays the optional full chord.

The Field Guide keeps the last pennant the player chooses after a correct cadence. Both Guide and Postcard Pairs show it after reload. A new performance replaces the saved design only when the player keeps it. A kept pennant plays a two-beat fanfare even with no seal. The browser check also compares the solo and answering pitches, tab switching, restart, mute and failed saves. Pennant Chorus collects one performed solo per instrument until all three sound together. Its score lasts for the session. The browser check verifies a chord assembled from different pennants and replacement of a collected pitch. Chorus Baton steps through the completed score in first-collection order or in reverse before playing the trio together. Guide and Postcard Pairs share the current beat. Starting the next collection or reloading clears the baton. Infinity Loop lights a separate arc for each completed direction. Ringing the two outer voices preserves the current baton beat. Both panels share the loop for the session. Ringing also opens a Loop Inlay. The middle instrument and its collected pitch set the diamond once per ring. Wrong guesses leave the round open. Cut prism keeps the solved score across reloads. The left facet plays its first two voices and the right plays its last two. The active trio can change independently. Prism Crossing asks for the two outer voices of a saved prism. Match their facets in either requested order. The first answer plays two voices and the second plays all three. Wrong answers keep your place, and a reload returns the prism to free play. Lantern Walk opens after a completed crossing. Visit three distinct lantern posts within 12 blocks of each other to sound the three solos in crossing order and draw a constellation. Star Survey asks which visited post faces a longest opposite span, counting ties. Surveying it plays the two far voices once and marks the chosen viewpoint and baseline. Cairn at (7, 4) gives the map a close comparison against the eight-block Arch–Pool span. Midpoint Beacon uses the span selected in Star Survey. Aim at a closest grid cell to its midpoint to light a beacon and hear the observing lantern’s solo. The flat map supplies the glass height. Beacon Relay visits the two ends of the surveyed span in order of distance from the selected glass. Either endpoint can lead a tie. The first plays its saved solo. The second completes the full chord and draws an infinity ribbon. Ribbon Return recalls the actual last endpoint from the lit glass. Visit the observer, then the original lead, to sound the endpoint duet and light the center star. Star Lens matches the observer’s chart to cyan, purple or orange glass and projects the original three-by-three Star Loom pattern. A matching lens can repeat the display silently. Star Trace maps the projected chart’s columns to the three lanterns in visit order. Either of two tied columns can win. The chosen stop plays once and its double underline lasts for the walk. Skyprint keeps the observer chart, winning column and selected lantern’s instrument and pitch only when pressed. Its paper score can be played or shown silently after a reload. Sky Dial mounts the kept card in an eight-notch frame. Its column sets the target and its saved voice plays on each aligned compass reading. Star Orbit shares the dial needle. A clock launches from square home, sounds the recorded pitch at the diamond satellite, and answers with the chart pitch back home. The saved instrument sets the clockwise distance and plays both notes.

Orbit Echo opens when a Star Orbit closes. Match the pitch from satellite to home by turning the shared needle to rise, level or fall and reading with the shard. The two points join on success and both pitches sound together on the saved instrument, with one note for unison. Each completed orbit earns one sounding answer.

Echo Bloom grows from a solved echo. Plant at the contour notch, then open the rose and mint petals in either order. Both panels share the flower. A new orbit or newly pressed print clears it.

Nectar Flight remembers which wing opened first. After a full bloom, use honeycomb to retrace the petals in reverse and deliver pollen to the seed. Both panels share the same bee, route and notes.

Pollen Print follows Nectar Flight in both Field Guide panels. Deliver the pollen, aim the needle at the rose and mint wings, and press the ink sac once at each notch. The impressions share the dial session and clear on relaunch.

Butterfly Drift unlocks once both Pollen Print wings are inked. Release at any notch with the feather and recall at the opposite notch. Both panels show the same flight and notes. Reduced-motion mode shows the landing position immediately.

Drift Postmark lets a recalled flight replace the one stored postmark. It keeps the original launch notch and score. Both panels can play the chord even after reloading or replacing the current Skyprint.

Postmark Trail uses a kept Drift Postmark on its own. Chart the center table in either Field Guide panel, then tap the launch and recall stones to play the two notes. The walk resets on reload. Run the desktop and touch check with `node website/qa/postmark-trail.cjs <field-guide-url>`.

Crosswind Rosette opens after a Postmark Trail delivery. Choose one perpendicular stone for a four-petal Sun or three-petal Tide. Both Field Guide panels share the choice until the next chart or reload.

Rosette Weave gives each bloom a shuttle. Follow the three stone tops in the flower’s order. The last stitch plays the printed chord and fills the triangle. The Postmark Trail Chrome check covers the audible and muted weaves in both panels.

Woven Swatch lets a player keep a finished cloth triangle and pluck its three pins in a frame. Both Field Guide panels share the saved swatch and frame angle.

Swatch Reel lets the reader record any three musical pins on a kept swatch and step through the phrase. The guide panels share the current reel for the session. Replacing the swatch or reloading clears the reel.

Reel Strip keeps a completed three-beat phrase on this device. Read it in either direction after closing the reel or replacing the original swatch. The first backward tap starts at the last column.

Strip Countermelody opens at `/field-guide/?play=countermelody#pairs`. Start with the sample or a kept strip. The Guide and Postcard Pairs share the current exercise until reload.

Canon Lanterns unlocks after the third Strip Countermelody answer. Solve the print and its one-beat-delayed answer by counting distinct pitches on each of four pulses.

Lantern Compass follows the four lit lamps. Read each turn relative to the previous bearing and play the corresponding cardinal pad. The chart and its turn log are shared between both guide panels for the current session.

Lantern Waypoint follows the compass. Survey four one-block bearings at your own pace. When the chart folds, mark the endpoint on the nine-marker grid. You can retry a marker or replay the bearings.

Homeward Lights unlocks at the sealed waypoint. Trace the four footprints back to the desk to light the return map and play the score in reverse order.

Stamp a Hearth Postcard after the fourth Homeward Light. The guide keeps one card on this device until you replace it. Its four lamps play at your pace, and silent view preserves your place.

Play Hearth Window with a kept postcard. Match each lamp with a single or twin pane to hear its pulse and light the glass. Pane progress is shared across the two panels for the current session.

Shadow Mosaic opens after all four Hearth Window panes are fitted. Cast Dawn to reflect columns or Dusk to reflect rows, then tap the four floor tiles in pane order. Recasting silently starts a new projection.

After finishing a Shadow Mosaic, compose a Mosaic Melody by choosing four tiles. Repeats count. Tap Play next beat to hear each recorded pulse. Clearing the phrase or casting a new light lets you compose again.

Pendulum Coda opens when the fourth Mosaic Melody beat is recorded. Start the pendulum, then match recorded tiles 1, 2, 3, 4, 3, 2 and 1. Misses are silent. Restarting the pendulum preserves your phrase, while clearing the phrase or casting a new mosaic resets the coda.

Fold a completed Pendulum Coda into a Coda Scorefold. The guide saves the casting light, the original strip and the four recorded corners on this device. Play seven swings at your pace or open Quiet view to read all seven corners. Complete another coda to replace your fold.

Load a saved fold into the Scorefold Music Box. Trim either end, then turn the crank to play the selected panels in a loop. Restore all panels to rewind the seven-panel score. Reloading the page keeps the saved fold and clears the music box.

For a Clockwork Duet, engage the second comb on a loaded Music Box. Each crank pairs the next lead panel with the panel equally far from the other end of the loop. The two combs share pitches and sound each distinct note once. Trimming one end of the folded score changes which corners pair up. Switching back to solo preserves your next panel. Meet marks one shared panel. Echo marks separate panels with the same notes. Harmony marks different sets of notes.

With Clockwork Duet engaged, arm the Escapement Dial to capture three pairs of panels. Meet occurs on the shared middle panel of an odd loop of three or more. Cross requires consecutive cranks through the middle two panels of an even loop. Return requires consecutive cranks from the last panel to the first in a loop of two or more. Trimming, restoring the full loop and switching combs break the sequence and keep the captured pairs. Play next capture cycles through Meet, Cross and Return independently of the crank. Restart dial clears the captures.

Dial Rondo opens when the escapement dial has all three captured pairs. Audition a motion to choose it as the refrain, then conduct five saved chords in A–B–A–C–A order. The refrain stays fixed through the fifth beat. Rewinding the rondo lets you start a fresh phrase with the latest audition. The guide shares the phrase between panels and shows every beat while muted.

Finish all five Dial Rondo beats to earn a Rondo Folio print. The most recent finished phrase supplies the print, even if another phrase is underway. Printing keeps its source score, captured panel pairs and chosen refrain on this device. The folio plays independently of the jukebox. Reloading keeps the printed sheet and returns its reader to beat one.

With a kept Rondo Folio, listen to three recorded pairs from printed beats one, two and four. Read the original lead and answer panel numbers, then identify Meet, Cross or Return. Correct answers stamp the strip. A new print or practice restart clears the strip. The folio keeps its own playback position while you solve the soundcheck.

After the third proof stamp, start Soundcheck Reprise to play the earned motions from right to left (printed folio beats four, two and one). Each correct motion plays the saved lead and answer panels and fills a chord on the return strip. An incorrect motion holds the same beat in silence. Check your place during a run or play again after the last chord. Clearing the reprise preserves the proof and the folio reader. Restarting the soundcheck, printing a replacement or reloading clears reprise progress.

Finish Soundcheck Reprise to unlock Reprise Duet. Each call sounds the lead panel from one of the three completed chords. Read the printed lead and answer numbers, then choose Lower, Same or Higher to play the saved answer alone. A missed reply holds the call in silence. Call and answer appear as a circle and a diamond on the score. Clearing the duet keeps the completed reprise and folio reader. Replaying the reprise starts a fresh duet.

Duet Inversion opens after the third Reprise Duet reply. Stamps three, two and one sound their original answer panels first. Compare each lead panel number with that answer and choose Lower, Same or Higher to play the lead. The diamond marks the answer call and the circle marks the lead reply. Replaying a call holds your place. Starting the original duet again clears the inversion. The paper reader still advances independently.

After completing Duet Inversion, choose **Lead calls** or **Answer calls** to play the opening panel of each stamp in Duet Curtain Call. **Play reply** sounds the other panel and records the exchange. Read the finished score from stamp three to one, then choose a new caller to start again. Restarting either duet clears the curtain call. The folio reader keeps its own place.

**Curtain Rewind** opens after the third curtain call reply. Each press of **Play rewind note** plays one original panel. Read stamps one to three, reply then caller, to hear the six notes in reverse performance order. Press again after beat six to replay. A new curtain call arrangement clears the rewind. The active beat, role and panel appear in both guide views while muted.

**Rewind Playbill** lets you keep the six recorded panels after a complete Curtain Rewind. **Keep playbill** saves one copy on this device. Choose **Replace playbill** to save another finished arrangement over it. Use **Play playbill note** to hear one saved panel, or **Rewind playbill** to return to the first reply silently. The playbill survives a reload or a fresh performance. In Minecraft, use plain paper on the north face of the same note block to print it and hand it to another player.

**Playbill Spotlight** turns a kept Rewind Playbill into a three-cue lighting score. Choose the caller on stamp 1, the reply on stamp 2 and the caller on stamp 3. The correct voice lights its lamp and plays the original panel. Use **Check cue** to read your place or **Play again** after the third lamp. Replacing the print starts a fresh show. In Minecraft, hold a printed playbill and tap the top of an empty lectern, then use its west face for Lead or east face for Answer.

**Spotlight Marquee** opens when all three Spotlight lamps are lit. **Next · North** starts at stamp one and **Previous · South** starts at stamp three. Either button moves the lit arch around the stamps and plays the selected caller or reply from your saved print. The portable reader keeps its place. **Play again** starts a fresh Spotlight. In Minecraft, use the north or south face of the same empty lectern.

**Marquee Medley** lets you arrange the three winning chords after selecting a stamp on the marquee. Pin any three stamps, including repeats. **Play medley** sounds one slot per tap and loops to slot one. Browse other lamps while keeping your setlist and playback position. **Play again** clears the setlist for the next show. At the same empty lectern, use west to pin and east to play.

**Medley Encore** opens when all three pinned slots have played. Start the encore, then answer slots three, two and one. Browse to the stamp pinned in each slot and choose **Submit stamp**. A match plays its chord and fills a pennant. A miss leaves the same cue waiting. In Minecraft, sneak-tap the top of the lectern to start or restart the encore, browse with north or south, and tap west to submit. The normal top tap starts a fresh Spotlight.

**Encore Rosette** opens after the third encore match. Keep the rosette to preserve your playbill and pinned stamps on this device. Play its three petals to hear the chords from slots three, two and one. Rewind returns to the first petal silently. A new encore can replace the kept rosette. In Minecraft, tap the top of the finished lectern with plain paper, use the rosette in the air to play, or sneak-use it to rewind. You can give it to another player.

**Rosette Round** pairs neighboring petals from a kept rosette. Start at petal one and use East or West to hear both petals together. Three consecutive steps in one direction close the wreath. Change direction to begin another lap, or reset silently at the top. The portable petal reader keeps its own place.

**Wreath Cadence** follows a closed Rosette Round from its starting petal in the direction you played. Audition both ends of each edge, then mark Echo for the same pitches or Harmony for different pitches. Each correct mark plays the joined chord. Three marks complete the cadence.

**Wreath Trio** opens after the third Wreath Cadence mark. Choose departure, arrival or both for each directed edge, then play the arrangement one beat at a time. The fourth tap loops back to beat one. Restarting the cadence clears the arrangement and keeps the portable rosette.

**Petal Canon** unlocks after playing through all three Wreath Trio beats. Each press plays one pulse of the round. The echo follows the lead one beat later. A fifth press loops, and playing the original trio keeps its own place.

**Canon Cutoff** opens after performing all four Petal Canon pulses. Keep the lead or the echo on each pulse, with a silent rest when that voice sits out. Replay the four choices one at a time, or start a fresh take. The original trio and canon keep their own places.

**Cutoff Flip** opens after you replay every pulse of a finished Canon Cutoff take. Tap south to perform the opposite voice on the same pulse. The two-column score shows the kept voice, the flipped voice and their notes or rests. A fresh take clears the flip.

For a focused WebKit check, run `GUIDE_BROWSER=webkit node website/qa/strip-countermelody.cjs <field-guide-url-or-standalone-file> --cutoff-flip` from the repository root with Playwright and its WebKit browser installed. The fixture exercises both keyboard playback and muted touch.

**Flip Weave** opens once all four Cutoff Flip pulses have played. At the original empty lectern, use a plain stick on west or east. West alternates kept and flipped voices starting with kept, and east starts with flipped. Both share the next pulse. Switch sides during the phrase, or follow one through all four. A fresh take clears the weave. Run the focused guide test with `--flip-weave`.

**Shuttle Return** saves the four actual lane choices when you finish a Flip Weave lap. Use Play return pulse in the guide, or touch the top of the same empty lectern with a plain stick in Minecraft. The saved score runs from source pulse four to one, including silent rests. A partial lap leaves the score and listening position intact. Completing the lap replaces the score and starts its return at four. Use `--shuttle-return` for the focused guide regression.

**Shuttle Sampler** opens when you have played all four returns of the current saved lap. Sample first and Sample last draw from the lowest and highest remaining original pulse. Each uses that pulse’s recorded lane, voice and notes, including silence. With one place left, both picks reach it. The fourth pick refills the board. In Minecraft, use a plain stick on the north or south side of the same empty lectern. Completing another outbound lap clears the sampler until its full return is played. Run the focused guide regression with `--shuttle-sampler`.

**Sampler Ribbon** turns the four source pulses you actually sampled into a repeatable listening puzzle. Trace first or Trace last to reach the next target from the low or high end of a fresh set. A miss is silent. The final pulse accepts either choice, then the ribbon loops. Your next three ordinary samples leave the previous ribbon and its position available. A fourth sample replaces it. In the game, sneak-use a plain stick on the north or south side of the same empty lectern. Use `--sampler-ribbon` for the focused guide regression.

**Ribbon Rotation** unlocks after four correct Sampler Ribbon traces. Turn left or right to move the chosen start by one recorded slot. Each silent turn clears the last-played marker and cues that new start. Play rotated pulse to hear the saved source in forward circular order. The dial stays put while you retrace the same ribbon or make up to three new ordinary sampler picks. Completing a new set locks its dial until you solve the replacement ribbon. In Minecraft, sneak-use a plain stick on west, east or top of the same empty lectern. Use `--ribbon-rotation` for the focused guide regression.

**Ribbon Keepsake** can be printed after a full rotation from one start. Turning clears a pending print. Playing further keeps it available until claimed. Each completed lap can earn one print, and the printed score plays independently after reloading the guide or replacing the original ribbon. The guide stores one keepsake on this device. In Minecraft, sneak-tap the lectern top with plain paper, then use the printed item in the air. Sneak-use to rewind. Run the guide check with `--ribbon-keepsake`.

**Stitch Signals** opens with a saved Ribbon Keepsake. Listen to each stitch in printed order. Signal notes or rest after listening. A missed signal leaves the same stitch open. Listen again after four matches to start another round. The flags label each match and reveal its pitches or rest with sound muted. Run the guide check with `--stitch-signals`.

**Signal Hocket** opens after all four Stitch Signals match. Play a stitch as a call now or send it to the reply on the following beat. The fifth beat releases the final reply. The score labels the two lanes, their original source numbers, queued stitches and rests. Starting another flag round or reprinting closes the hocket. Run the focused guide check with `--signal-hocket`.

**Hocket Spool** captures a finished five-beat Signal Hocket. Take the first or last remaining beat. After five picks it refills on the next tap. A partial new Hocket keeps the previous spool. Another finished phrase replaces it, and starting the flags again clears it.

**Spool Coda** folds a completed spool in pick order. Play picks one and five, two and four, then the single center. Solo plays the first pick in each pair. Together combines their original pitches, including silence. A partial refill keeps the previous coda. Completing five new picks replaces it.

**Coda Unfold** unlocks after all three folds of Spool Coda finish, capturing the folded pick order and the outer/inner pair modes. Unfold reverses the coda from center to inner pair to outer pair. Center plays once; Unfold kept replays each pair’s saved mode, and Unfold flipped inverts it, deduplicating shared pitches and preserving rests. A partial Spool Coda, partial Hocket Spool refill, or partial new Signal Hocket retains the active Coda Unfold; finishing all three folds of a new coda replaces it, and finishing a new five-beat Signal Hocket or restarting Stitch Signals clears it. Run the focused guide check with `--coda-unfold`.

**Unfold Echo** unlocks when all three steps of Coda Unfold finish, capturing the unfolded pick order and the actual modes played on Inner and Outer (`cursor = 0`). Echo forward advances `(step + 1) % 3` and Echo backward steps `(step + 2) % 3` across Center, Inner, and Outer, deduplicating shared pitches and preserving silent rests. A partial Coda Unfold (1–2 steps), partial Spool Coda (1–2 folds), partial Hocket Spool refill (1–4 picks), or partial Signal Hocket (1–4 beats) retains Unfold Echo; finishing all three steps of Coda Unfold replaces it and resets `cursor = 0`; finishing a new five-beat Signal Hocket or restarting Stitch Signals clears it. In Minecraft, tap the anchored frame with a plain iron ingot to echo forward or sneak-tap to echo backward. Run the focused guide check with `--unfold-echo`.

**Echo Cadence** records the step each Unfold Echo tap plays. Every third tap captures the pick order, the recorded Inner and Outer modes, and the three steps actually walked, which can repeat (Forward, Backward, Backward gives Center, Inner, Center). Play cadence replays the current beat with its recorded mode. Accent pair sounds both picks of an Inner or Outer pair; Center still plays once. Either button advances one beat and wraps after three. Shared pitches sound once and rests stay silent. Unplayed cards show the recorded participation, and played cards show what actually sounded. A partial Echo walk, any Coda Unfold progress (including a third step that replaces Unfold Echo), any Spool Coda progress, a partial Hocket Spool refill, or a partial Signal Hocket keeps the cadence. The next completed three-tap walk replaces it and starts again at beat 1. Finishing a new five-beat Signal Hocket or restarting Stitch Signals clears it. In Minecraft, tap the anchored frame with plain quartz to play the cadence or sneak-tap to accent pairs. Run the focused guide check with `--echo-cadence`.
