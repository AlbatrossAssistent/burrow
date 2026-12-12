"use strict";
// The AI can read the glucose data (tool glucose_info): everything the diabetes alarm knows. From the phone's engine in the Android
// app (Moonbase or Moonbase Gluco: value, readings of the last 5 hours, insulin CamAPS gave, alarm state, the user's levels and
// settings, sugar to eat, sports), else from the PC (what Gluco sent it: the newest value and 3 hours), else from Gluco's encrypted
// mailbox on the server (glucobox.js). Read-only. Uses app.js's CHAT_TOOLS, CHAT_TOOLS_HINT and pcCall; loaded after app.js.
(() => {
  const hm = (t) => new Date(t).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });
  const ago = (t) => { const m = Math.round((Date.now() - t) / 60000); return m < 1 ? "just now" : m < 60 ? m + " min ago" : Math.floor(m / 60) + " h " + (m % 60) + " min ago"; };
  const series = (rows) => (rows || []).map(([t, v]) => hm(t) + " " + v).join(", ");
  function observedFields(readings, fromNotification = false) {
    const units = { activeInsulin: "U", infusionRate: "U/h", carbsShown: "g", bolusDelivered: "U" };
    if (!fromNotification) Object.assign(units, { calculatorCarbsGrams: "g", calculatorTotalUnits: "U",
      bolusReviewUnits: "U", mealFormGrams: "g", mealOrSnackFormGrams: "g", hypoTreatmentFormGrams: "g",
      slowMealFormGrams: "g", boostSecondsSeen: "s", easeOffSecondsSeen: "s", reservoirUnits: "U", pumpBatteryPercent: "%", lastBolusUnits: "U", glucoseTarget: "mg/dL", insulinToday: "U", insulinYesterday: "U", glucoseToday: "mg/dL", glucoseYesterday: "mg/dL", pumpContactMinutesAgo: "min", sensorDataMinutesAgo: "min", reservoirFilledMinutes: "min", sensorInsertedMinutes: "min", sensorEndsInMinutes: "min", lastCalibrationMinutes: "min", autoMode: "1 = on" });
    const observations = {};
    for (const [field, unit] of Object.entries(units)) {
      const row = readings?.[field];
      if (!Number.isFinite(row?.value) || !Number.isSafeInteger(row.seenAt) || Date.now() - row.seenAt >= 86400000 || row.seenAt > Date.now()) continue;
      observations[field] = { value: row.value, unit, [fromNotification ? "notification_posted_at" : "screen_seen_at"]: new Date(row.seenAt).toISOString() };
    }
    if (Object.keys(observations).length) return { observations, note: fromNotification ? "Last labeled values in CamAPS notifications. Times are notification posting times. Carbohydrates may be entries. Each field is a snapshot." : "Each field is a separate observation at its screen_seen_at time. Calculator, meal form and bolus review values can be edited or cancelled. Only bolusDelivered explicitly labels delivery. Mode timers give the remaining time shown then. These snapshots do not establish meals eaten, current mode, dose history, or a basis for a dose." };
  }
  // CamAPS's landscape graph, read from a screenshot every 15 min on a companion phone (pictures read to ~1 min and ~0.05 U/h)
  function camapsGraph(w) {
    if (!w?.chart && !(w?.events || []).length) return undefined;
    const kinds = { meal: "meal (bolus + carbs)", correction: "correction bolus", hypoTreatment: "carbs for a low", slowMeal: "long-lasting meal (carbs spread over time)" };
    const span = (s) => hm(s.start) + "-" + hm(s.end) + " " + s.rate + " U/h";
    const c = w.chart;
    return {
      read: c ? ago(c.readAt) : null,
      basal_given: c ? c.delivered.filter((s) => !s.planned).map(span).join(", ") : undefined,
      basal_planned_ahead: c ? c.delivered.filter((s) => s.planned).map(span).join(", ") || "none shown" : undefined,
      usual_basal: c ? c.usual.map(span).join(", ") : undefined,
      markers_last_48h: (w.events || []).map((e) => ({ at: hm(e.at), day: new Date(e.at).toDateString(), kind: kinds[e.kind] || e.kind, units: e.units ?? undefined, grams: e.grams ?? undefined, until: e.until ? hm(e.until) : undefined, still_covering: e.ongoing || undefined })),
      loop_changes_to_insulin: (w.basal?.changes || []).length ? {
        added_last_3h_units: w.basal.added3h, taken_away_last_3h_units: w.basal.removed3h, added_last_24h_units: w.basal.added24h, taken_away_last_24h_units: w.basal.removed24h,
        changes: w.basal.changes.slice(-12).map((x) => ({ from: hm(x.start), to: hm(x.end), what: x.kind === "more" ? "added insulin" : x.kind === "less" ? "took insulin away" : "stopped insulin", extra_units: x.extra, glucose_at_start_mg_dl: x.glucoseStart ?? undefined, glucose_at_end_mg_dl: x.glucoseEnd ?? undefined, glucose_was: x.trend > 0 ? "rising" : x.trend < 0 ? "falling" : "steady" })),
        note: "Basal rate above the usual rate = the loop added insulin, below = it took some away, zero = stopped. CamAPS does not say why; the glucose is only what it was at that time.",
      } : undefined,
      note: "Read from a picture of CamAPS's graph: solid line = insulin rate given/planned by the loop, dotted = usual basal. Not a dose log.",
    };
  }
  // What the patient typed into CamAPS's meal and bolus screens on this phone (followed while typing, every change of a number)
  function camapsEntries(e) {
    if (!e || !(e.sessions || []).length) return undefined;
    const kinds = { meal: "meal", correction: "correction", hypoTreatment: "carbs for a low", slowMeal: "long-lasting meal" };
    return {
      given_today: e.count ? { entries: e.count, units: Math.round(e.patientUnitsToday * 100) / 100, added_by_patient_over_camaps_suggestion: Math.round(e.addedByPatientToday * 20) / 20 } : "none",
      entries_last_48h: e.sessions.map((s) => ({
        at: hm(s.start), day: new Date(s.start).toDateString(), kind: kinds[s.kind] || s.kind, being_typed_now: s.typing || undefined,
        carbs_g: s.carbs ?? undefined, carbs_first_typed_g: s.carbsFirst != null && s.carbsFirst !== s.carbs ? s.carbsFirst : undefined,
        camaps_suggested_units: s.calculated ?? undefined, final_units: s.units ?? undefined, added_by_patient_units: s.addedByPatient ?? undefined,
        times_a_number_was_changed: s.corrections, seen_as_given: s.confirmed,
      })),
      note: "Read from CamAPS's screens while the patient typed. 'Suggested' is the calculator's own number for the carbs shown; 'added' is what the patient changed on top. Entries not seen as given may have been cancelled.",
    };
  }
  function fromPhone(g) {
    const out = {
      source: g.via === "gluco" ? "Moonbase Gluco on this phone" : "the Moonbase app on this phone", unit_shown: (g.lock && g.lock.unit) === "mmol" ? "mmol/L" : "mg/dL",
      values_in: "mg/dL (divide by 18 for mmol/L)",
      now: g.last != null ? { value: g.last, at: hm(g.lastAt), age: ago(g.lastAt), change_per_minute: g.perMin != null ? Math.round(g.perMin * 10) / 10 : null, about_30_min_ago: g.ago30 ?? null } : null,
      readings_last_5h: series(g.readings),
      camaps_screen: observedFields(g.camapsScreen?.readings),
      camaps_screen_text: g.camapsScreen?.texts || undefined,
      camaps_graph: camapsGraph(g.camapsScreen?.wide),
      camaps_entries: camapsEntries(g.camapsScreen?.entries),
      forecast: g.forecast ? { from: hm(g.forecast.from), in_30_min: g.forecast.in30, in_60_min: g.forecast.in60, in_120_min: g.forecast.in120, insulin_working_units: g.forecast.iob, carbs_left_grams: g.forecast.cob,
        one_unit_lowers_mg_dl: g.forecast.isf, grams_per_unit: g.forecast.cr, usual_error_after_60_min: g.forecast.mae60 ?? undefined,
        note: "Gluco's own estimate from insulin, carbs, the loop's basal changes and the recent trend. Not a basis for a dose." } : undefined,
      camaps_notifications: observedFields(g.camapsScreen?.notificationReadings, true),
      insulin_amounts_seen_in_notifications_last_6h: (g.insulin || []).map(([t, u]) => hm(t) + " " + u + " U").join(", ") || "none seen",
      alarm: { on: !!g.on, ringing: !!g.alarming, ringing_kind: g.alarming ? (g.kind === "low" && g.urgentNow ? "urgent low" : g.kind) : null, ring_through_do_not_disturb: g.dnd !== false,
        high_alarm_on: g.alarmHigh !== false, no_sensor_alarm_on: g.alarmNodata !== false, vibrate: g.vibrate !== false, ring_again_every_min: g.repeat, quiet_after_stop_min: g.quiet,
        sound_high: g.soundHigh, sound_low: g.soundLow, volume_high_pct: g.volHigh, volume_low_pct: g.volLow },
      levels: g.rules ? { urgent_low_under: g.rules.urgent, low_under: g.rules.under, low_for_min: g.rules.underMin, high_over: g.rules.high, high_for_min: g.rules.hold, no_sensor_for_min: g.rules.nodata, own_levels: !!g.ownLevels, defaults: g.defaults } : null,
      falling_quickly_notice: { on: g.fallOn !== false, from_mgdl_per_min: g.fallRate || 2 },
      sugar_to_eat: { wanted_level: g.eatTarget, one_gram_raises_by: g.eatPerG, extra_while_sports_pct: g.eatSport, round_up: g.eatRound !== false,
        doing_sports: (g.sportUntil || 0) > Date.now() ? "until " + hm(g.sportUntil) : "no", eat_now_grams: g.eatG ?? null },
      notes: "A backup alarm reading CamAPS FX's notification, not a medical device. Sugar-to-eat is the user's own rule of thumb.",
    };
    return out;
  }
  async function glucoseForAI() {
    const A = window.AlbatrossAndroid;
    if (A && A.glucose) { try { const g = JSON.parse(A.glucose()); if (g && (g.on || g.last != null || Object.keys(g.camapsScreen?.readings || {}).length || Object.keys(g.camapsScreen?.notificationReadings || {}).length)) return JSON.stringify(fromPhone(g)); } catch {} }
    let pc = null;
    try { const d = await pcCall("/pc/shortcuts", null, "GET"); if (d.glucose) pc = { got: d.glucose.at, camaps_screen: observedFields(d.screenReadings), camaps_notifications: observedFields(d.notificationReadings, true), source: "the PC (sent by Moonbase Gluco)", values_in: "mg/dL", now: { value: d.glucose.v, trend_arrow: d.glucose.arrow, at: hm(d.glucose.at), age: ago(d.glucose.at) }, readings_last_3h: series(d.glucoseHist), levels: { urgent_low_under: d.glucose.urgent, low_under: d.glucose.low, high_over: d.glucose.high } }; } catch {}
    // the PC has nothing fresh (or is off): the reading Gluco left in its mailbox, when it is newer
    if (window.glucoBox && (!pc || Date.now() - pc.got > 15 * 60e3)) {
      const b = await glucoBox.read().catch(() => null);
      if (b && (!pc || b.at > pc.got)) return JSON.stringify({ source: "Moonbase Gluco's mailbox (the phone sends it encrypted)", values_in: "mg/dL", camaps_screen: pc?.camaps_screen, camaps_notifications: pc?.camaps_notifications, now: { value: b.v, trend_arrow: b.arrow, at: hm(b.at), age: ago(b.at) }, readings: series(b.hist) });
    }
    if (pc) return JSON.stringify(pc);
    return JSON.stringify({ error: "No glucose data here: Moonbase Gluco isn't set up on this phone, connected to the PC, or it hasn't sent a reading yet." });
  }
  window.glucoseForAI = glucoseForAI;
  if (typeof CHAT_TOOLS === "undefined") return;
  CHAT_TOOLS.push({ key: "glucose", name: "glucose_info", need: "glucoseForAI",
    def: { type: "function", function: { name: "glucose_info", description: "Read the user's glucose (blood sugar) data from their diabetes alarm: the current value and trend, readings of the last hours, insulin CamAPS gave, whether an alarm rings, their alarm levels and settings, the sugar-to-eat calculator and whether they are doing sports. Call it whenever the user asks about their sugar, glucose, readings, lows or highs, insulin, alarms or how much to eat.", parameters: { type: "object", properties: {}, required: [] } } },
    async run() { return { out: await glucoseForAI() }; } });
  CHAT_TOOLS_HINT.glucose = "Glucose: when the user asks about their blood sugar, readings, trend, lows or highs, insulin, the diabetes alarm or how much sugar to eat, call glucose_info first and answer from it (times and values as given). Be clear and calm; you are not a doctor, and for an urgent low say to eat sugar now.";
})();
