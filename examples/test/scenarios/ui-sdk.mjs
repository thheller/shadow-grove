// ui-sdk
export default async (t) => {
  await t.goto("/ui-sdk/");
  await t.waitText("Release notifications");

  // 1. lifecycle, sync, and events
  const swSel = "[data-test='lifecycle-switch']";
  t.assert(await t.evaluate(`document.querySelector(${JSON.stringify(swSel)}).getAttribute("role")`) === "switch",
    "lifecycle switch has role=switch");
  t.assert(await t.evaluate(`document.querySelector(${JSON.stringify(swSel)}).getAttribute("aria-checked")`) === "true",
    "lifecycle switch starts checked");
  t.assert(await t.text("[data-test='lifecycle-status']") === "on", "initial KV status is on");

  let log = await t.logOf(() => t.click(swSel));
  t.assert(await t.evaluate(`document.querySelector(${JSON.stringify(swSel)}).getAttribute("aria-checked")`) === "false",
    "clicking lifecycle switch flips aria-checked to false");
  t.assert(await t.text("[data-test='lifecycle-status']") === "off", "KV status updates to off");
  t.assert(log.includes("switch") && log.includes(":value false") && log.includes(":reason :press"),
    `switch event logged structured payload:\n${log}`);

  // 2. synchronous cancellation
  const guardedSel = "[data-test='guarded-switch']";
  t.assert(await t.evaluate(`document.querySelector(${JSON.stringify(guardedSel)}).getAttribute("aria-checked")`) === "true",
    "guarded switch starts enabled");
  await t.click("[data-test='lock-switch']");
  t.assert(await t.evaluate(`document.querySelector("[data-test='lock-switch']").checked`) === true,
    "lock checkbox is checked");

  log = await t.logOf(() => t.click(guardedSel));
  t.assert(await t.evaluate(`document.querySelector(${JSON.stringify(guardedSel)}).getAttribute("aria-checked")`) === "true",
    "locked switch vetoes transition via ui/cancel!");
  t.assert(await t.text("[data-test='guarded-status']") === "enabled",
    "uncontrolled guarded switch preserves enabled state");
  t.assert(log.includes(":canceled? true"), `cancelation logged:\n${log}`);

  await t.click("[data-test='lock-switch']");
  log = await t.logOf(() => t.click(guardedSel));
  t.assert(await t.evaluate(`document.querySelector(${JSON.stringify(guardedSel)}).getAttribute("aria-checked")`) === "false",
    "unlocking allows guarded switch to toggle");
  t.assert(await t.text("[data-test='guarded-status']") === "disabled",
    "guarded switch updates to disabled once unlocked");
  t.assert(log.includes(":canceled? false"), `uncanceled toggle logged:\n${log}`);

  // 3. composing parts on one element (:ui/parts [[tip :trigger] [pop :trigger]])
  const compSel = "[data-test='composed-trigger']";
  t.assert(await t.evaluate(`document.querySelector(${JSON.stringify(compSel)}).getAttribute("aria-haspopup")`) === "dialog",
    "tooltip channel does not clobber popover aria-haspopup=dialog");
  t.assert(await t.evaluate(`document.querySelector(${JSON.stringify(compSel)}).getAttribute("aria-expanded")`) === "false",
    "composed trigger starts with aria-expanded=false");

  await t.click(compSel);
  await t.waitFor(`!!document.querySelector("[data-test='composed-popover']")`, { message: "composed popover mounts" });
  const openState = await t.evaluate(`(() => {
    const btn = document.querySelector(${JSON.stringify(compSel)});
    const ctrlId = btn.getAttribute("aria-controls");
    const pop = ctrlId && document.getElementById(ctrlId);
    return {
      expanded: btn.getAttribute("aria-expanded"),
      haspopup: btn.getAttribute("aria-haspopup"),
      hasOpen: btn.hasAttribute("data-open"),
      hasClosed: btn.hasAttribute("data-closed"),
      popRole: pop?.getAttribute("role"),
      popMatch: pop === document.querySelector("[data-test='composed-popover']")
    };
  })()`);
  t.assert(openState.expanded === "true", `expected aria-expanded=true, got ${openState.expanded}`);
  t.assert(openState.haspopup === "dialog", `expected aria-haspopup=dialog, got ${openState.haspopup}`);
  t.assert(openState.hasOpen === true, "composed trigger exposes data-open while popover is open");
  t.assert(openState.hasClosed === false, "closed tooltip channel does not re-apply data-closed");
  t.assert(openState.popRole === "dialog" && openState.popMatch, "aria-controls points to open dialog popover");

  await t.key("Escape");
  await t.waitFor(`!document.querySelector("[data-test='composed-popover']")`, { message: "Escape closes composed popover" });
  t.assert(await t.evaluate(`document.querySelector(${JSON.stringify(compSel)}).getAttribute("aria-expanded")`) === "false",
    "aria-expanded restores to false after Escape");

  // 4. explicit ids and aliasing
  const idChecks = await t.evaluate(`(() => {
    const pTrig = document.querySelector("[data-test='prefixed-trigger']");
    const pPanel = document.querySelector("[data-test='prefixed-panel']");
    const aTrig = document.querySelector("[data-test='aliased-trigger']");
    const aPanel = document.querySelector("[data-test='aliased-panel']");
    return {
      pTrigId: pTrig?.getAttribute("id"),
      pTrigControls: pTrig?.getAttribute("aria-controls"),
      pPanelId: pPanel?.getAttribute("id"),
      pPanelLabelledBy: pPanel?.getAttribute("aria-labelledby"),
      aTrigId: aTrig?.getAttribute("id"),
      aTrigControls: aTrig?.getAttribute("aria-controls"),
      aPanelId: aPanel?.getAttribute("id"),
      aPanelLabelledBy: aPanel?.getAttribute("aria-labelledby")
    };
  })()`);
  t.assert(idChecks.pTrigId === "notes-trig-summary", `expected prefixed trigger id, got ${idChecks.pTrigId}`);
  t.assert(idChecks.pPanelId === "notes-panel-summary", `expected prefixed panel id, got ${idChecks.pPanelId}`);
  t.assert(idChecks.pTrigControls === "notes-panel-summary", `expected prefixed aria-controls, got ${idChecks.pTrigControls}`);
  t.assert(idChecks.pPanelLabelledBy === "notes-trig-summary", `expected prefixed aria-labelledby, got ${idChecks.pPanelLabelledBy}`);

  t.assert(idChecks.aTrigId === "custom-panel-trigger", `expected :dom-id on trigger, got ${idChecks.aTrigId}`);
  t.assert(idChecks.aPanelId === "custom-panel-body", `expected :dom-id on panel, got ${idChecks.aPanelId}`);
  t.assert(idChecks.aTrigControls === "custom-panel-body",
    `aria-controls should alias to custom-panel-body, got ${idChecks.aTrigControls}`);
  t.assert(idChecks.aPanelLabelledBy === "custom-panel-trigger",
    `aria-labelledby should alias to custom-panel-trigger, got ${idChecks.aPanelLabelledBy}`);

  // 5. imperative controls (ui/open!, ui/close!, ui/toggle!)
  t.assert(await t.text("[data-test='imp-status']") === "closed", "imperative panel starts closed");
  t.assert(!(await t.exists("[data-test='imp-panel']")), "closed collapsible panel is unmounted");

  log = await t.logOf(() => t.click("[data-test='imp-open']"));
  await t.waitFor(`!!document.querySelector("[data-test='imp-panel']")`, { message: "ui/open! mounts panel" });
  t.assert(await t.text("[data-test='imp-status']") === "open", "status updates to open");
  t.assert(await t.evaluate(`document.querySelector("[data-test='imp-trigger']").getAttribute("aria-expanded")`) === "true",
    "trigger aria-expanded reflects ui/open!");
  t.assert(log.includes(":reason :imperative") && log.includes(":source :programmatic"),
    `imperative open logged reason/source:\n${log}`);

  await t.click("[data-test='imp-close']");
  await t.waitFor(`!document.querySelector("[data-test='imp-panel']")`, { message: "ui/close! unmounts panel" });
  t.assert(await t.text("[data-test='imp-status']") === "closed", "status updates to closed");

  await t.click("[data-test='imp-toggle']");
  await t.waitFor(`!!document.querySelector("[data-test='imp-panel']")`, { message: "ui/toggle! re-opens panel" });
  t.assert(await t.text("[data-test='imp-status']") === "open", "ui/toggle! flipped panel open");
};
