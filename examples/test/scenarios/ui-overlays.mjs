// ui-overlays: Top Layer popovers, modal dialogs, nested alert dialogs, slide-over drawers, and persistent toasts
export default async (t) => {
  await t.goto("/ui-overlays/");
  await t.waitText("Workspace Settings");

  const pointerPress = async (selector) => {
    await t.evaluate(`(() => {
      const el = document.querySelector(${JSON.stringify(selector)});
      if (!el) throw new Error("missing element: " + ${JSON.stringify(selector)});
      const r = el.getBoundingClientRect();
      const opts = {
        bubbles: true,
        composed: true,
        cancelable: true,
        pointerId: 1,
        pointerType: "mouse",
        button: 0,
        buttons: 1,
        clientX: Math.round(r.left + Math.min(4, r.width / 2)),
        clientY: Math.round(r.top + Math.min(4, r.height / 2)),
      };
      el.dispatchEvent(new PointerEvent("pointerdown", opts));
      el.dispatchEvent(new PointerEvent("pointerup", { ...opts, buttons: 0 }));
    })()`);
    await t.settle();
  };

  // 1. Multi-trigger Popover inside overflow: clip + cancelable outside-press
  await t.click("[data-test='pop-trigger-api-gateway']");
  await t.waitFor(`!!document.querySelector("[data-test='quick-popover-content'][data-open]")`, {
    message: "popover opens on first trigger",
  });
  const popTopLayer = await t.evaluate(`document.querySelector("[data-test='quick-popover-content']").matches(":popover-open")`);
  t.assert(popTopLayer, "popover is promoted to Top Layer (:popover-open)");
  t.assert((await t.text("[data-test='quick-popover-content']")).includes("API Gateway"), "popover shows first trigger payload");

  // Switch directly to second trigger and verify payload handoff
  await t.click("[data-test='pop-trigger-worker-queue']");
  await t.waitFor(`document.querySelector("[data-test='quick-popover-content']")?.innerText.includes("Worker Queue")`, {
    message: "popover updates payload when switching to second trigger",
  });

  // Escape closes popover
  await t.key("Escape");
  await t.waitFor(`!document.querySelector("[data-test='quick-popover-content']")`, {
    message: "Escape closes popover",
  });

  // Enable "Block outside-press" and verify outside press is canceled via ui/cancel!
  await t.click("[data-test='block-outside-toggle']");
  await t.click("[data-test='pop-trigger-api-gateway']");
  await t.waitFor(`!!document.querySelector("[data-test='quick-popover-content'][data-open]")`, {
    message: "popover opens while block-outside-press is enabled",
  });
  const cancelLog = await t.logOf(() => pointerPress("[data-test='popover-outside-target']"));
  t.assert(cancelLog.includes(":canceled? true"), "outside-press cancellation logged");
  t.assert(
    await t.evaluate(`!!document.querySelector("[data-test='quick-popover-content'][data-open]")`),
    "popover stays open when outside-press is canceled",
  );

  // Escape still closes popover even when outside-press is blocked
  await t.key("Escape");
  await t.waitFor(`!document.querySelector("[data-test='quick-popover-content']")`, {
    message: "Escape closes popover even with outside-press blocked",
  });
  await t.click("[data-test='block-outside-toggle']");

  // 2. Modal Dialog + nested Select + Toast + nested Alert Dialog + 2-deep Escape stack
  await t.click("[data-test='open-settings-dialog']");
  await t.waitFor(`!!document.querySelector("[data-test='settings-dialog-content'][data-open]")`, {
    message: "modal dialog opens",
  });
  const dlgAttrs = await t.evaluate(`(() => {
    const el = document.querySelector("[data-test='settings-dialog-content']");
    return {
      role: el?.getAttribute("role"),
      modal: el?.getAttribute("aria-modal"),
      topLayer: el?.matches(":popover-open"),
    };
  })()`);
  t.assert(dlgAttrs.role === "dialog", "dialog has role=dialog");
  t.assert(dlgAttrs.modal === "true", "dialog has aria-modal=true");
  t.assert(dlgAttrs.topLayer === true, "dialog is in Top Layer");

  // Open nested Select inside modal Dialog, then Escape closes ONLY the Select
  await t.click("[data-test='env-select-trigger']");
  await t.waitFor(`!!document.querySelector("[data-test='env-select-content'][data-open]")`, {
    message: "nested select opens inside modal dialog",
  });
  await t.key("Escape");
  await t.waitFor(`!document.querySelector("[data-test='env-select-content']")`, {
    message: "Escape closes nested select",
  });
  t.assert(
    await t.evaluate(`!!document.querySelector("[data-test='settings-dialog-content'][data-open]")`),
    "parent dialog stays open after Escape closes nested select",
  );

  // Fire toast from inside modal, then open nested Alert Dialog
  await t.click("[data-test='modal-toast-btn']");
  await t.waitFor(`document.querySelectorAll("[data-test='toast-card']").length >= 1`, {
    message: "toast fired from inside modal",
  });

  await t.click("[data-test='open-reset-alert']");
  await t.waitFor(`!!document.querySelector("[data-test='reset-alert-content'][data-open]")`, {
    message: "nested alert dialog opens",
  });
  const alertCheck = await t.evaluate(`(() => {
    const alertEl = document.querySelector("[data-test='reset-alert-content']");
    const vp = document.querySelector("[data-test='toast-viewport']");
    return {
      role: alertEl?.getAttribute("role"),
      modal: alertEl?.getAttribute("aria-modal"),
      toastTopLayer: vp?.matches(":popover-open"),
      toastInert: vp?.inert,
    };
  })()`);
  t.assert(alertCheck.role === "alertdialog", "nested alert has role=alertdialog");
  t.assert(alertCheck.modal === "true", "nested alert has aria-modal=true");
  t.assert(alertCheck.toastTopLayer === true, "toast viewport remains :popover-open above alert dialog");
  t.assert(!alertCheck.toastInert, "persistent toast viewport is exempt from modal inert");

  // First Escape closes Alert Dialog while parent Dialog remains open
  await t.key("Escape");
  await t.waitFor(`!document.querySelector("[data-test='reset-alert-content']")`, {
    message: "first Escape closes nested alert dialog",
  });
  t.assert(
    await t.evaluate(`!!document.querySelector("[data-test='settings-dialog-content'][data-open]")`),
    "parent dialog remains open after closing nested alert dialog",
  );

  // Second Escape closes parent Dialog
  await t.key("Escape");
  await t.waitFor(`!document.querySelector("[data-test='settings-dialog-content']")`, {
    message: "second Escape closes parent dialog",
  });

  // Clear modal toast before moving on
  await t.click("[data-test='toast-clear-btn']");
  await t.waitFor(`document.querySelectorAll("[data-test='toast-card']").length === 0`, {
    message: "cleared toasts",
  });

  // 3. Composed :ui/parts Tooltip + Slide-over Drawer trigger
  const preDrawer = await t.evaluate(`(() => {
    const trig = document.querySelector("[data-test='drawer-tooltip-trigger']");
    return {
      haspopup: trig?.getAttribute("aria-haspopup"),
      expanded: trig?.getAttribute("aria-expanded"),
    };
  })()`);
  t.assert(preDrawer.haspopup === "dialog", "composed trigger preserves aria-haspopup=dialog");
  t.assert(preDrawer.expanded === "false", "composed trigger starts with aria-expanded=false");

  await t.click("[data-test='drawer-tooltip-trigger']");
  await t.waitFor(`!!document.querySelector("[data-test='drawer-content'][data-open]")`, {
    message: "drawer opens on composed trigger click",
  });
  const openDrawer = await t.evaluate(`(() => {
    const trig = document.querySelector("[data-test='drawer-tooltip-trigger']");
    const ctrlId = trig?.getAttribute("aria-controls");
    const target = ctrlId ? document.getElementById(ctrlId) : null;
    return {
      expanded: trig?.getAttribute("aria-expanded"),
      hasOpen: trig?.hasAttribute("data-open"),
      hasClosed: trig?.hasAttribute("data-closed"),
      targetRole: target?.getAttribute("role"),
      targetSide: target?.getAttribute("data-side"),
    };
  })()`);
  t.assert(openDrawer.expanded === "true", "drawer trigger sets aria-expanded=true while open");
  t.assert(openDrawer.hasOpen === true, "composed trigger exposes data-open while drawer is open");
  t.assert(openDrawer.hasClosed === false, "closed tooltip channel does not re-apply data-closed");
  t.assert(openDrawer.targetRole === "dialog", "trigger aria-controls resolves to open drawer dialog");
  t.assert(openDrawer.targetSide === "left", "drawer exposes data-side=left");

  await t.key("Escape");
  await t.waitFor(`!document.querySelector("[data-test='drawer-content']")`, {
    message: "Escape closes drawer",
  });
  const postDrawerExpanded = await t.evaluate(`document.querySelector("[data-test='drawer-tooltip-trigger']")?.getAttribute("aria-expanded")`);
  t.assert(postDrawerExpanded === "false", "drawer trigger aria-expanded returns to false after Escape");

  // Re-open drawer, select a workspace section, verify KV state updates & drawer closes
  await t.click("[data-test='drawer-tooltip-trigger']");
  await t.waitFor(`!!document.querySelector("[data-test='drawer-content'][data-open]")`, {
    message: "drawer re-opens",
  });
  await t.click("[data-test='drawer-item-deployments']");
  await t.waitFor(`!document.querySelector("[data-test='drawer-content']")`, {
    message: "selecting drawer item closes drawer",
  });
  t.assert((await t.text("[data-test='current-section']")).includes("Deployments"), "drawer selection updates section state");

  // 4. Persistent Top-Layer Toasts: fire toast card & dismiss via close button
  await t.click("[data-test='toast-urgent-btn']");
  await t.waitFor(`document.querySelectorAll("[data-test='toast-card']").length === 1`, {
    message: "urgent toast renders in viewport",
  });
  const toastInfo = await t.evaluate(`(() => {
    const card = document.querySelector("[data-test='toast-card']");
    return {
      role: card?.getAttribute("role"),
      live: card?.getAttribute("aria-live"),
      tone: card?.getAttribute("data-tone"),
      text: card?.innerText,
    };
  })()`);
  t.assert(toastInfo.role === "alert", "urgent toast has role=alert");
  t.assert(toastInfo.live === "assertive", "urgent toast has aria-live=assertive");
  t.assert(toastInfo.tone === "danger", "urgent toast exposes data-tone=danger");
  t.assert(toastInfo.text.includes("Quota threshold reached"), "toast card shows title");

  await t.click("[data-test='toast-close']");
  await t.waitFor(`document.querySelectorAll("[data-test='toast-card']").length === 0`, {
    message: "close button dismisses toast card",
  });
};
