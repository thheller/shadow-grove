// ui-select: single keyword select + 200-item zero-rerender searchable multi-select combobox
export default async (t) => {
  await t.goto("/ui-select/");
  await t.waitFor(`document.querySelector("[data-test='region-select-trigger']")`);

  const attr = (sel, name) => t.evaluate(`document.querySelector(${JSON.stringify(sel)})?.getAttribute(${JSON.stringify(name)})`);

  // --- 1. single select with keyword values ---
  t.assert(await attr("[data-test='region-select-trigger']", "role") === "combobox",
    "non-searchable select trigger has role=combobox");
  t.assert((await t.text("[data-test='region-select-trigger']")).includes("US East (Virginia)"),
    "single select shows initial region label");
  t.assert(await t.text("[data-test='region-select-value']") === ":us-east",
    "single select holds keyword :us-east");

  await t.click("[data-test='region-select-trigger']");
  await t.waitFor(`(() => {
    const c = document.querySelector("[data-test='region-select-content']");
    return c && (!c.matches || c.matches(":popover-open"));
  })()`, { message: "single select opens in Top Layer" });
  await t.waitFor(`(() => {
    const list = document.querySelector("[data-test='region-select-list']");
    const first = document.querySelector("[data-test='region-opt-us-east']");
    return list && first && first.hasAttribute("data-highlighted") && (document.activeElement === list || list.contains(document.activeElement));
  })()`, { message: "single select highlights initial option and focuses listbox on open" });

  // select EU Central via keyboard (ArrowDown x2 from :us-east -> :us-west -> :eu-central, then Enter)
  await t.key("ArrowDown");
  await t.key("ArrowDown");
  await t.key("Enter");
  await t.waitFor(`!document.querySelector("[data-test='region-select-content']")`,
    { message: "single select closes after keyboard selection" });
  t.assert((await t.text("[data-test='region-select-trigger']")).includes("EU Central (Frankfurt)"),
    "single select label updated to EU Central (Frankfurt)");
  t.assert(await t.text("[data-test='region-select-value']") === ":eu-central",
    "single select keyword value updated to :eu-central");

  // select AP Northeast via click
  await t.click("[data-test='region-select-trigger']");
  await t.waitFor(`document.querySelector("[data-test='region-opt-ap-northeast']")`,
    { message: "single select reopens with options" });
  await t.click("[data-test='region-opt-ap-northeast']");
  await t.waitFor(`!document.querySelector("[data-test='region-select-content']")`,
    { message: "single select closes after click selection" });
  t.assert((await t.text("[data-test='region-select-trigger']")).includes("AP Northeast (Tokyo)"),
    "single select label updated to AP Northeast (Tokyo)");
  t.assert(await t.text("[data-test='region-select-value']") === ":ap-northeast",
    "single select keyword value updated to :ap-northeast");

  // --- 2. 200-item searchable multi-select combobox ---
  const chipCount = () => t.evaluate(`document.querySelectorAll("[data-test='module-chip']").length`);
  t.assert(await chipCount() === 2, "combobox starts with 2 selected chips");
  t.assert(await attr("[data-test='module-combo-trigger']", "role") === null,
    "searchable combobox trigger does not duplicate role=combobox");

  await t.click("[data-test='module-combo-trigger']");
  await t.waitFor(`(() => {
    const c = document.querySelector("[data-test='module-combo-content']");
    const inp = document.querySelector("[data-test='module-combo-input']");
    return c && inp && (!c.matches || c.matches(":popover-open")) && document.activeElement === inp && Boolean(inp.getAttribute("aria-activedescendant"));
  })()`, { message: "combobox opens in Top Layer, focuses search input, and sets aria-activedescendant" });

  t.assert(await attr("[data-test='module-combo-input']", "role") === "combobox",
    "search input holds role=combobox");
  t.assert(await attr("[data-test='module-combo-trigger']", "role") === null,
    "trigger still has no role=combobox while open");
  t.assert(await t.evaluate(`document.querySelectorAll("[data-test='module-combo-list'] [role='option']").length`) === 200,
    "combobox listbox renders all 200 module options");

  // arrowing through 200 items must cause 0 component re-renders
  const rendersBefore = await t.renders("[data-test='module-combo-root']");
  t.assert(Number.isFinite(rendersBefore) && rendersBefore >= 1, `valid initial render count (${rendersBefore})`);

  for (let i = 0; i < 5; i++) {
    await t.key("ArrowDown");
  }

  const rendersAfter = await t.renders("[data-test='module-combo-root']");
  t.assert(rendersAfter === rendersBefore,
    `combobox host did not re-render on ArrowDown highlight (before=${rendersBefore}, after=${rendersAfter})`);

  const hiCheck = await t.evaluate(`(() => {
    const inp = document.querySelector("[data-test='module-combo-input']");
    const list = document.querySelector("[data-test='module-combo-list']");
    const hi = [...list.querySelectorAll("[data-highlighted]")];
    return {
      count: hi.length,
      hiId: hi[0]?.getAttribute("id") ?? null,
      activeDesc: inp?.getAttribute("aria-activedescendant") ?? null,
    };
  })()`);
  t.assert(hiCheck.count === 1, `expected exactly 1 highlighted option, got ${hiCheck.count}`);
  t.assert(Boolean(hiCheck.hiId) && hiCheck.activeDesc === hiCheck.hiId,
    "aria-activedescendant matches the highlighted option id");

  // fuzzy filter "router" and select with Enter -> chip count increases from 2 to 3
  await t.type("[data-test='module-combo-input']", "router");
  await t.waitFor(`(() => {
    const visible = [...document.querySelectorAll("[data-test='module-combo-list'] [role='option']")].filter((el) => !el.hidden);
    return visible.length === 1 && visible[0].textContent.includes("Core Router") && visible[0].hasAttribute("data-highlighted");
  })()`, { message: "fuzzy search filters and highlights Core Router" });
  await t.key("Enter");
  await t.waitFor(`document.querySelectorAll("[data-test='module-chip']").length === 3`,
    { message: "Enter selects matching option and increases chip count to 3" });

  // fuzzy filter "m42" and select with Enter -> chip count increases from 3 to 4
  await t.fill("[data-test='module-combo-input']", "m42");
  await t.waitFor(`(() => {
    const visible = [...document.querySelectorAll("[data-test='module-combo-list'] [role='option']")].filter((el) => !el.hidden);
    return visible.length >= 1 && visible[0].textContent.includes("pkg-42 / mod-42") && visible[0].hasAttribute("data-highlighted");
  })()`, { message: "fuzzy search matches and highlights generated module m42" });
  await t.key("Enter");
  await t.waitFor(`document.querySelectorAll("[data-test='module-chip']").length === 4`,
    { message: "Enter selects m42 and increases chip count to 4" });

  // Escape closes listbox
  await t.key("Escape");
  await t.waitFor(`!document.querySelector("[data-test='module-combo-content']")`,
    { message: "Escape closes combobox listbox" });
  t.assert(await attr("[data-test='module-combo-trigger']", "aria-expanded") === "false",
    "combobox trigger aria-expanded resets to false");

  // Clear All empties selection
  await t.click("[data-test='module-combo-clear']");
  await t.waitFor(`document.querySelectorAll("[data-test='module-chip']").length === 0`,
    { message: "Clear all empties selection" });
  t.assert(await t.evaluate(`document.querySelector("[data-test='module-combo-clear']")?.disabled === true`),
    "Clear all disables itself once selection is empty");
};
