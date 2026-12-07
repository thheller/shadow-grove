// ui-controls
export default async (t) => {
  await t.goto("/ui-controls/");
  await t.waitText("Audio monitoring");

  // 1. switch
  const swSel = "[data-test='monitor-switch']";
  t.assert(await t.evaluate(`document.querySelector(${JSON.stringify(swSel)}).getAttribute("role")`) === "switch",
    "switch has role=switch");
  t.assert(await t.evaluate(`document.querySelector(${JSON.stringify(swSel)}).getAttribute("aria-checked")`) === "true",
    "switch starts aria-checked=true");

  await t.click(swSel);
  t.assert(await t.evaluate(`document.querySelector(${JSON.stringify(swSel)}).getAttribute("aria-checked")`) === "false",
    "switch click flips aria-checked to false");
  t.assert(await t.text("[data-test='monitor-status']") === "off", "switch status updates to off");

  await t.click("[data-test='monitor-disabled']");
  await t.click(swSel);
  t.assert(await t.evaluate(`document.querySelector(${JSON.stringify(swSel)}).getAttribute("aria-checked")`) === "false",
    "disabled switch ignores clicks");
  await t.click("[data-test='monitor-disabled']");

  // 2. slider: keyboard Shift+ArrowRight live update vs keyup commit + Home -> 0
  const volSel = "[data-test='volume-thumb']";
  const volInit = await t.evaluate(`(() => {
    const el = document.querySelector(${JSON.stringify(volSel)});
    return {
      role: el.getAttribute("role"),
      now: el.getAttribute("aria-valuenow"),
      text: el.getAttribute("aria-valuetext")
    };
  })()`);
  t.assert(volInit.role === "slider", `expected role=slider, got ${volInit.role}`);
  t.assert(volInit.now === "60" && volInit.text === "60%", `expected initial 60 / 60%, got ${JSON.stringify(volInit)}`);
  t.assert(await t.text("[data-test='volume-commits']") === "0", "volume starts with 0 commits");

  await t.focus(volSel);
  await t.cdp("Input.dispatchKeyEvent", {
    type: "rawKeyDown",
    key: "ArrowRight",
    code: "ArrowRight",
    windowsVirtualKeyCode: 39,
    nativeVirtualKeyCode: 39,
    modifiers: 8,
  });
  await t.settle();

  t.assert(await t.evaluate(`document.querySelector(${JSON.stringify(volSel)}).getAttribute("aria-valuenow")`) === "70",
    "Shift+ArrowRight updates live value by +10 immediately");
  t.assert(await t.evaluate(`document.querySelector(${JSON.stringify(volSel)}).getAttribute("aria-valuetext")`) === "70%",
    "Shift+ArrowRight updates aria-valuetext immediately");
  t.assert(await t.text("[data-test='volume-live']") === "70%", "live badge shows 70%");
  t.assert(await t.text("[data-test='volume-committed']") === "60%", "committed value stays at 60% before keyup");
  t.assert(await t.text("[data-test='volume-commits']") === "0", "commit count stays 0 before keyup");

  await t.cdp("Input.dispatchKeyEvent", {
    type: "keyUp",
    key: "ArrowRight",
    code: "ArrowRight",
    windowsVirtualKeyCode: 39,
    nativeVirtualKeyCode: 39,
    modifiers: 8,
  });
  await t.settle();

  t.assert(await t.text("[data-test='volume-committed']") === "70%", "keyup commits 70%");
  t.assert(await t.text("[data-test='volume-commits']") === "1", "keyup increments commit count once");

  await t.key("Home");
  t.assert(await t.evaluate(`document.querySelector(${JSON.stringify(volSel)}).getAttribute("aria-valuenow")`) === "0",
    "Home jumps slider to min 0");
  t.assert(await t.evaluate(`document.querySelector(${JSON.stringify(volSel)}).getAttribute("aria-valuetext")`) === "0%",
    "Home updates aria-valuetext to 0%");
  t.assert(await t.text("[data-test='volume-committed']") === "0%", "Home commits 0%");

  // 2b. slider: hover pointermove before and after drag release causes zero drift
  const toneSel = "[data-test='tone-thumb']";
  const toneBefore = await t.evaluate(`document.querySelector(${JSON.stringify(toneSel)}).getAttribute("aria-valuenow")`);
  t.assert(toneBefore === "0", `expected tone to start at 0, got ${toneBefore}`);

  // Hover without button pressed must not move slider
  await t.evaluate(`(() => {
    const track = document.querySelector("[data-test='tone-track']");
    const thumb = document.querySelector("[data-test='tone-thumb']");
    const rect = track.getBoundingClientRect();
    const rightX = rect.left + rect.width * 0.8;
    const midY = rect.top + rect.height * 0.5;
    track.dispatchEvent(new PointerEvent("pointermove", {
      pointerId: 1, pointerType: "mouse", buttons: 0, clientX: rightX, clientY: midY, bubbles: true
    }));
    thumb.dispatchEvent(new PointerEvent("pointermove", {
      pointerId: 1, pointerType: "mouse", buttons: 0, clientX: rightX, clientY: midY, bubbles: true
    }));
  })()`);
  await t.settle();
  const afterHover = await t.evaluate(`document.querySelector(${JSON.stringify(toneSel)}).getAttribute("aria-valuenow")`);
  t.assert(afterHover === "0", `hover without click caused drift: before=${toneBefore} after=${afterHover}`);

  // Drag thumb and release on window
  await t.evaluate(`(() => {
    const track = document.querySelector("[data-test='tone-track']");
    const thumb = document.querySelector("[data-test='tone-thumb']");
    const rect = track.getBoundingClientRect();
    const rightX = rect.left + rect.width * 0.8;
    const midY = rect.top + rect.height * 0.5;
    thumb.dispatchEvent(new PointerEvent("pointerdown", {
      pointerId: 1, pointerType: "mouse", button: 0, buttons: 1, clientX: rightX, clientY: midY, bubbles: true
    }));
    window.dispatchEvent(new PointerEvent("pointerup", {
      pointerId: 1, pointerType: "mouse", button: 0, buttons: 0, clientX: rightX, clientY: midY, bubbles: true
    }));
  })()`);
  await t.settle();
  const afterRelease = await t.evaluate(`document.querySelector(${JSON.stringify(toneSel)}).getAttribute("aria-valuenow")`);
  t.assert(Number(afterRelease) > 0, `drag to 80% should move tone positive, got ${afterRelease}`);
  t.assert((await t.text("[data-test='tone-live']")) === (await t.text("[data-test='tone-committed']")),
    "pointerup commits tone value");

  // Hover after release must not stay stuck dragging
  await t.evaluate(`(() => {
    const track = document.querySelector("[data-test='tone-track']");
    const rect = track.getBoundingClientRect();
    const leftX = rect.left + rect.width * 0.15;
    const midY = rect.top + rect.height * 0.5;
    window.dispatchEvent(new PointerEvent("pointermove", {
      pointerId: 1, pointerType: "mouse", buttons: 0, clientX: leftX, clientY: midY, bubbles: true
    }));
  })()`);
  await t.settle();
  const afterPostReleaseHover = await t.evaluate(`document.querySelector(${JSON.stringify(toneSel)}).getAttribute("aria-valuenow")`);
  t.assert(afterRelease === afterPostReleaseHover,
    `hover after pointerup caused drift: expected=${afterRelease} got=${afterPostReleaseHover}`);

  // 3. number input
  const inpSel = "[data-test='gain-input']";
  t.assert(await t.evaluate(`document.querySelector(${JSON.stringify(inpSel)}).getAttribute("role")`) === "spinbutton",
    "number input has role=spinbutton");
  t.assert(await t.evaluate(`document.querySelector(${JSON.stringify(inpSel)}).getAttribute("aria-valuenow")`) === "20",
    "number input starts at 20");

  await t.focus(inpSel);
  await t.key("ArrowUp");
  t.assert(await t.evaluate(`document.querySelector(${JSON.stringify(inpSel)}).getAttribute("aria-valuenow")`) === "20.5",
    "ArrowUp steps by +0.5");
  t.assert(await t.text("[data-test='gain-live']") === "20.5 dB", "gain live shows 20.5 dB");
  t.assert(await t.text("[data-test='gain-committed']") === "20.5 dB", "gain keyup commits 20.5 dB");

  await t.key("End");
  t.assert(await t.evaluate(`document.querySelector(${JSON.stringify(inpSel)}).getAttribute("aria-valuenow")`) === "30",
    "End clamps to max 30");
  t.assert(await t.text("[data-test='gain-committed']") === "30.0 dB", "End commits 30.0 dB");

  await t.click("[data-test='gain-dec']");
  t.assert(await t.evaluate(`document.querySelector(${JSON.stringify(inpSel)}).getAttribute("aria-valuenow")`) === "29.5",
    "decrement button steps down to 29.5");
  t.assert(await t.text("[data-test='gain-committed']") === "29.5 dB", "decrement commits 29.5 dB");

  await t.click("[data-test='gain-inc']");
  t.assert(await t.evaluate(`document.querySelector(${JSON.stringify(inpSel)}).getAttribute("aria-valuenow")`) === "30",
    "increment button steps back up to 30");
  t.assert(await t.text("[data-test='gain-committed']") === "30.0 dB", "increment commits 30.0 dB");

  // 4. segmented control
  const segSel = "[data-test='layout-seg']";
  const segInit = await t.evaluate(`(() => {
    const group = document.querySelector(${JSON.stringify(segSel)});
    const items = [...group.querySelectorAll("[role='radio']")];
    const tabZero = items.filter((el) => el.getAttribute("tabindex") === "0");
    return {
      role: group.getAttribute("role"),
      count: items.length,
      tabZeroCount: tabZero.length,
      activeText: tabZero[0]?.textContent.trim(),
      activeChecked: tabZero[0]?.getAttribute("aria-checked")
    };
  })()`);
  t.assert(segInit.role === "radiogroup", `expected role=radiogroup, got ${segInit.role}`);
  t.assert(segInit.count === 4, `expected 4 radio items, got ${segInit.count}`);
  t.assert(segInit.tabZeroCount === 1, `expected single tabindex=0 item, got ${segInit.tabZeroCount}`);
  t.assert(segInit.activeText === "Standard" && segInit.activeChecked === "true",
    `expected Standard active initially, got ${JSON.stringify(segInit)}`);

  await t.focus(`${segSel} [role='radio'][tabindex='0']`);
  await t.key("ArrowRight");
  t.assert(await t.text("[data-test='layout-value']") === "expanded",
    "ArrowRight advances selection from standard to expanded");

  await t.key("ArrowRight");
  t.assert(await t.text("[data-test='layout-value']") === "auto",
    "ArrowRight wraps around from expanded to auto");

  const segAfter = await t.evaluate(`(() => {
    const items = [...document.querySelectorAll(${JSON.stringify(`${segSel} [role='radio']`)})];
    const tabZero = items.filter((el) => el.getAttribute("tabindex") === "0");
    return {
      tabZeroCount: tabZero.length,
      activeText: tabZero[0]?.textContent.trim(),
      focusedText: document.activeElement?.textContent.trim()
    };
  })()`);
  t.assert(segAfter.tabZeroCount === 1 && segAfter.activeText === "Auto" && segAfter.focusedText === "Auto",
    `roving tabindex and focus followed wrap-around: ${JSON.stringify(segAfter)}`);
};
