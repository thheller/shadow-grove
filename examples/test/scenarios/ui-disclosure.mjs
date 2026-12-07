// ui-disclosure: collapsible, accordion (multi & non-collapsible single), tabs
export default async (t) => {
  await t.goto("/ui-disclosure/");
  await t.waitFor(`document.querySelector("[data-test='collapsible-trigger']")`);

  // --- 1. collapsible ---
  const attr = (sel, name) => t.evaluate(`document.querySelector(${JSON.stringify(sel)})?.getAttribute(${JSON.stringify(name)})`);

  t.assert(await attr("[data-test='collapsible-trigger']", "aria-expanded") === "false", "collapsible starts closed");
  t.assert(!(await t.exists("[data-test='collapsible-panel']")), "collapsible panel starts unmounted");

  await t.click("[data-test='collapsible-trigger']");
  await t.waitFor(`document.querySelector("[data-test='collapsible-panel']")`, { message: "collapsible panel mounts on open" });
  t.assert(await attr("[data-test='collapsible-trigger']", "aria-expanded") === "true", "collapsible aria-expanded flips to true");
  const panelId = await attr("[data-test='collapsible-panel']", "id");
  t.assert(Boolean(panelId) && await attr("[data-test='collapsible-trigger']", "aria-controls") === panelId,
    "collapsible aria-controls matches panel id");

  await t.click("[data-test='collapsible-trigger']");
  t.assert(await attr("[data-test='collapsible-trigger']", "aria-expanded") === "false", "collapsible aria-expanded flips back to false");
  await t.waitFor(`!document.querySelector("[data-test='collapsible-panel']")`, { message: "collapsible panel unmounts cleanly after exit" });

  // --- 2. accordion: multi-open ---
  t.assert(await attr("[data-test='multi-trigger-build']", "aria-expanded") === "true", "multi accordion :build starts open");
  t.assert(await t.exists("[data-test='multi-panel-build']"), "multi accordion :build panel mounted");
  t.assert(await attr("[data-test='multi-trigger-cache']", "aria-expanded") === "false", "multi accordion :cache starts closed");

  await t.click("[data-test='multi-trigger-cache']");
  await t.waitFor(`document.querySelector("[data-test='multi-panel-cache']")`, { message: "multi accordion :cache panel mounts" });
  t.assert(await attr("[data-test='multi-trigger-build']", "aria-expanded") === "true", "opening :cache keeps :build open");
  t.assert(await attr("[data-test='multi-trigger-cache']", "aria-expanded") === "true", "multi accordion :cache is open");
  t.assert(await t.exists("[data-test='multi-panel-build']"), "multi accordion :build panel remains mounted");

  // --- 2b. accordion: single non-collapsible ---
  t.assert(await attr("[data-test='single-trigger-summary']", "aria-expanded") === "true", "single accordion :summary starts open");
  t.assert(await attr("[data-test='single-trigger-summary']", "aria-disabled") === "true",
    "sole open item in non-collapsible accordion has aria-disabled=true");

  await t.click("[data-test='single-trigger-summary']");
  await t.settle(50);
  t.assert(await attr("[data-test='single-trigger-summary']", "aria-expanded") === "true",
    "clicking sole open item keeps it open");
  t.assert(await t.exists("[data-test='single-panel-summary']"),
    "sole open panel stays mounted");

  await t.click("[data-test='single-trigger-checklist']");
  await t.waitFor(`document.querySelector("[data-test='single-panel-checklist']")`, { message: "switching single accordion mounts :checklist" });
  await t.waitFor(`!document.querySelector("[data-test='single-panel-summary']")`, { message: "switching single accordion unmounts :summary" });
  t.assert(await attr("[data-test='single-trigger-checklist']", "aria-expanded") === "true", ":checklist is now open");
  t.assert(await attr("[data-test='single-trigger-checklist']", "aria-disabled") === "true", ":checklist now holds aria-disabled=true");
  t.assert(await attr("[data-test='single-trigger-summary']", "aria-disabled") === null, ":summary no longer aria-disabled");

  // --- 3. tabs: :dom-id aliasing, panel wiring & manual activation ---
  t.assert(await attr("[data-test='tab-overview']", "id") === "custom-overview-tab",
    "first tab applies explicit :dom-id");
  const overviewCtrl = await attr("[data-test='tab-overview']", "aria-controls");
  const overviewPanel = await t.evaluate(`(() => {
    const p = document.getElementById(${JSON.stringify(overviewCtrl)});
    return p ? { role: p.getAttribute("role"), labelledby: p.getAttribute("aria-labelledby") } : null;
  })()`);
  t.assert(overviewPanel && overviewPanel.role === "tabpanel", "overview panel has role=tabpanel");
  t.assert(overviewPanel.labelledby === "custom-overview-tab",
    "overview panel aria-labelledby aliases automatically to custom-overview-tab");
  t.assert(!(await t.exists("[data-test='panel-metrics']")), "inactive :metrics panel is lazily unmounted");

  // sliding indicator is measured and visible
  await t.waitFor(`document.querySelector("[data-test='tabs-indicator']")?.hasAttribute("data-visible")`,
    { message: "tabs indicator becomes visible" });

  // click :metrics tab -> switches panel and wires aria-controls / aria-labelledby
  await t.click("[data-test='tab-metrics']");
  await t.waitFor(`document.querySelector("[data-test='panel-metrics']")`, { message: ":metrics panel mounts on click" });
  await t.waitFor(`!document.querySelector("[data-test='panel-overview']")`, { message: ":overview panel unmounts" });
  const metricsTabId = await attr("[data-test='tab-metrics']", "id");
  const metricsCtrl = await attr("[data-test='tab-metrics']", "aria-controls");
  const metricsPanel = await t.evaluate(`(() => {
    const p = document.getElementById(${JSON.stringify(metricsCtrl)});
    return p ? { role: p.getAttribute("role"), labelledby: p.getAttribute("aria-labelledby") } : null;
  })()`);
  t.assert(metricsPanel && metricsPanel.role === "tabpanel", "metrics panel has role=tabpanel");
  t.assert(Boolean(metricsTabId) && metricsPanel.labelledby === metricsTabId,
    "metrics panel aria-labelledby matches metrics tab id");

  // switch activation mode to :manual -> ArrowRight moves focus without activating until Enter
  await t.click("[data-test='mode-manual']");
  await t.waitFor(`document.querySelector("[data-test='mode-manual']")?.getAttribute("aria-checked") === "true"`,
    { message: "activation mode switches to manual" });

  await t.focus("[data-test='tab-metrics']");
  await t.key("ArrowRight");
  t.assert(await t.evaluate(`document.activeElement === document.querySelector("[data-test='tab-logs']")`),
    "ArrowRight moves roving focus to :logs tab");
  t.assert(await t.exists("[data-test='panel-metrics']"),
    "in manual mode, ArrowRight keeps :metrics panel active");
  t.assert(!(await t.exists("[data-test='panel-logs']")),
    "in manual mode, :logs panel does not mount before Enter");
  t.assert(await attr("[data-test='tab-metrics']", "aria-selected") === "true",
    "in manual mode, :metrics remains aria-selected=true until Enter");

  await t.key("Enter");
  await t.waitFor(`document.querySelector("[data-test='panel-logs']")`, { message: "Enter activates focused :logs tab" });
  await t.waitFor(`!document.querySelector("[data-test='panel-metrics']")`, { message: ":metrics panel unmounts after Enter" });
  t.assert(await attr("[data-test='tab-logs']", "aria-selected") === "true", ":logs tab becomes aria-selected=true");
};
