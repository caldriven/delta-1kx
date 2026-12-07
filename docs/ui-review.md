# UI / UX review — on hold

Reviewed 2026-12-05 on the phone (build `0.2-3833ee0+dirty`) plus a read of the UI code.
Batch 1 (items 1–5, 8) was done on 2026-12-07; it compiles but has not been checked on the phone. Item 9 followed the same day. Tick items off as they are done or dropped.

Screenshots are in `docs/ui-review/` (kept out of git: they show account balances and the key's last digits).
Code paths are under `app/src/main/java/com/alex/mfppro/ui/` unless noted.

**Suggested order:** Batch 1 (items 1–5, 8, 9) is small and low-risk. Batch 2 (14, 16, 17) touches most UI
files. Items 6, 7, 10, 11 change trading behaviour and need a decision each.

---

## A. Safety and wording

### 1. "Close all" means two different things
- [x] Screenshot: `ui-review/01-dashboard.png` — orange **Close all** in the position card (closes that one
  position) and **Close all** beside "Funded 5K" (closes every position), plus "Hold to close ALL 1 position".
- Code: `PositionActions.kt:128` (one position), `PortfolioScreen.kt:214` (whole account). The same
  single-position action is also "Close" (`PositionActions.kt:606`), "100%" (`OrderTicket.kt:455`), "All" (`QuickTrade.kt:240`).
- Suggestion: "Close position" for one, "Close all (n)" for the account. One word everywhere.
- Done: the whole of one position is **Close 100%** on the Dashboard card, the ticket and the quick bar ("Close position" does not fit a quarter-width button); the account button is **Close all (n)**. The Trade card keeps "Market close" beside "Post-only close" and "Chase close".

### 2. Confirm rules differ for the same action
- [x] Stops: chart drag always confirms (`TradeScreen.kt:256,677`); Breakeven and Guard SL follow the setting
  (`PositionActions.kt:106,110`); Save in the TP/SL dialog never confirms (`PositionActions.kt:258`).
- [x] Closes: "Hold to close ALL" asks again after the hold (`PortfolioScreen.kt:149-151`); account "Close all"
  always asks (`PortfolioScreen.kt:165,195`); per-position follows the setting, one tap when off (`PositionActions.kt:128`).
- Suggestion: route every stop change through `needsConfirm(Confirm.Order)`; treat the hold as the confirmation
  and drop the dialog after it; make the account button follow the "Confirm full closes" setting.
- Done: a TP/SL dragged on the chart follows "Confirm orders" (off = applied at once, with the execution type it already has or the last one chosen); the hold never asks again; the account button follows "Confirm full closes". Save in the TP/SL dialog is left as it is: the dialog is the confirmation.

### 3. Cancel-order dialog reads "Cancel" | "Cancel order"
- [x] Code: `Controls.kt:281`, used from `PositionActions.kt:519-520` and `TradeScreen.kt:335`.
- Suggestion: add a `dismiss` label to `ConfirmDialog` and use "Keep".

### 4. Touch targets that are too small for what they do
- [x] Mini "Close" chip on the Trade position card is a market close on 46×28dp (`PositionActions.kt:591`). Now 48×40dp; the position buttons (`PillBtn`) and `Act` buttons (Cancel, Close all) are 40dp tall too.
- [ ] Chart chips ~18–22dp (`TradeScreen.kt:752`, `:730`), MultiChart open icon 22dp (`MultiChart.kt:109`),
  sort headers with no padding (`OverviewScreen.kt:303`), switch 40×24dp. Only the sort headers are done (8dp above and below); the chart chips, the MultiChart icon and the switch are unchanged.
- [x] Text at 9sp for the breach floor price on the quick buttons (`QuickTrade.kt:341`); see `ui-review/05-trade-quickbar.png` ("MLL 0.3865").
- Suggestion: 40dp minimum hit area on anything that trades; 11sp minimum text.

### 5. Post only is set in the ticket but silently blocks quick-bar limit orders
- [x] Code: `QuickTrade.kt:158-159`. A **Post** chip sits beside the limit price on the quick bar; it is the same setting as the ticket's.
- Suggestion: show a "post only" chip on the quick bar when a limit is armed, tappable to turn off.

---

## B. Numbers that disagree between panels

### 6. Free margin is computed three ways (needs a decision)
- [ ] Screenshots: `ui-review/06-order-ticket.png` shows "Buying power $730.27"; `ui-review/05-trade-quickbar.png`
  tops out at $708 for the same account and leverage.
- Code: ticket `balance − margin` (`OrderTicket.kt:166-167`), quick bar the same ×0.97 (`QuickTrade.kt:115`),
  desktop `availableBalance` ×0.98 (`desktop/Ticket.kt:75,157`).
- Suggestion: one `buyingPower(acc, lev, capLeft)` in core, used by all three. Decide: keep the 3% haircut everywhere or nowhere.

### 7. Leverage differs for the same market (needs a decision)
- [ ] Code: ticket uses the saved value (`OrderTicket.kt:130`); quick bar always sends the pair maximum (`QuickTrade.kt:103`).
- Suggestion: show the leverage as a tappable chip on the quick bar, bound to the same saved value. Decide which should win.

### 8. Day / 24h / Today for one figure
- [x] Screenshots: `ui-review/02-markets-list.png` ("Day" sort, "Price · Day" column), `ui-review/03-analysis-charts.png` ("24h").
- Code: picker chip "Day" but rows "24h" (`TradeScreen.kt:914,947`), Overview "Day" (`OverviewScreen.kt:57,256`),
  MultiChart "24h" (`MultiChart.kt:114`), Trade header unlabelled (`TradeScreen.kt:458`).
- [x] Side wording: "Buy / Long" (`OrderTicket.kt:196`), "Long" (`QuickTrade.kt:154`), lowercase `buy` (`PositionActions.kt:503-505`).
- Suggestion: "Day" when it is since the daily open, "24h" only for the rolling figure; "Long / Short" everywhere.
- Done: the picker rows say "Day"; MultiChart keeps "24h" because it shows the feed's rolling figure; the Trade header figure is still unlabelled. The ticket says Long / Short. Order rows say Buy / Sell (capitalised): a sell that closes a long is not a short.

### 9. Symbol naming
- [ ] Screenshots: header "ETHFI" in `ui-review/04-trade-chart.png`; "ETHFIUSDT" on the card in `ui-review/01-dashboard.png`
  and in `ui-review/07-journal.png`.
- Suggestion: use `ticker(symbol, provider)` on position cards and Journal rows too.
- [x] Done the other way round: the cards and the Journal already used `ticker()`, and that was what added "USDT". `ticker()` now gives the bare symbol, so cards, Journal, dialogs, alerts, widgets and the Windows app all match the header and the market list.

---

## C. Flow

### 10. TP/SL at entry is the weakest path (needs a decision)
- [ ] Screenshot: `ui-review/06-order-ticket.png`.
- Code: the tick is off on every open and not remembered (`OrderTicket.kt:142,123`); two raw price fields
  (`OrderTicket.kt:472-476`) while the position dialog has % chips and sliders (`PositionActions.kt:192-236`);
  the quick bar cannot attach exits.
- Suggestion: reuse the position dialog's TP/SL block in the ticket, remember the tick, and optionally a default SL % for quick orders.

### 11. Same position card, different actions (needs a decision)
- [ ] Screenshots: 8 buttons on `ui-review/01-dashboard.png`; 3 on the Trade tab card (`ui-review/05-trade-quickbar.png`, bottom).
- Code: `PortfolioScreen.kt:172-176` (10dp radius) versus `TradeScreen.kt:600-602, 621-624` (12dp radius).
  Partial-close fractions differ: 25/50, 25/50/100, 25/50/75/All, slider.
- Suggestion: one `PositionCard` component and one fraction set (25/50/75/100).

### 12. Navigation
- [ ] Order opens a sheet, so the bar still highlights the previous tab: `ui-review/06-order-ticket.png` shows Journal highlighted.
- [ ] Settings gear only on Dashboard and Journal (`MainActivity.kt:206-209`); compare the headers in
  `ui-review/01-dashboard.png`, `02-markets-list.png`, `04-trade-chart.png`.
- [ ] The ticket has no market switcher (`OrderTicket.kt:293`) and always opens on Buy (`MainActivity.kt:183`).
- [ ] The under-chart tab and current page reset on restart (`MainActivity.kt:95-103`, `TradeScreen.kt:230`).
- [ ] The double-function tabs ("List / Analysis", "Chart / Trade") are only discoverable by tapping the tab twice.

### 13. Two dialog styles
- [ ] Code: `ConfirmDialog` with 48dp filled buttons (`Controls.kt:249`) versus Material text-button dialogs for
  TP/SL, Limit close, Remove API key, Liq guide (`PositionActions.kt:161,321`; `SettingsScreen.kt:243`; `TradeScreen.kt:1146`).
  The TP/SL error is written into the Save button label (`PositionActions.kt:259-263`).
- Suggestion: move TP/SL and Limit close onto the same side panel as the ticket, with an error line above the button.

---

## D. Visual

### 14. No spacing or type scale
- [ ] `Theme.kt` has colours only. In the code: 15 corner radii (8dp ×41, 10 ×40, 6 ×26, 12 ×16 …), 17 font
  sizes (12sp ×116, 11 ×115, 10 ×81 …), gutters of 8/10/12/14/16dp.
- Examples: card radius 12 (`PortfolioScreen.kt:344`), 14 (`AnalysisScreen.kt:234`), 22 (GlowCard); list rows
  14/8 (`OverviewScreen.kt:268`), 16/8 (`TradeScreen.kt:934`), 16/12 (`RiskPanel.kt:219`); titles 18/17/16/15sp.
- Suggestion: tokens `gutter = 12`, `card = 12`, `control = 8`, `title = 18sp`, `section = 15sp`, then replace literals file by file.
- [ ] Duplicate control families to merge: segmented (`Seg`, `SlideSwitch`, `MiniSwitch`, `PillTabs`,
  `AnalysisTabBar`, `UnderTab`, `SideTab`), buttons (`Act`, `PillBtn`, `SolidBtn`, two `QuickBtn`), label/value
  rows (`Info`, `Cell`, `HeadStat`, `MiniStat`, `Box_`, `ConfirmRow`).

### 15. Orange carries several meanings
- [ ] Screenshots: loss and floors in `ui-review/01-dashboard.png`; 1h/4h timeframe chips in `ui-review/04-trade-chart.png`;
  "Reset settings" in `ui-review/08-settings.png`; selected "Stop market" in `ui-review/09-settings-trading.png`.
- Code: `C.accent` is selection, caution (`RiskPanel.kt:261,272`; `OrderTicket.kt:434,493,498`) and the DLL line
  (`TradeScreen.kt:416`); pivots hard-coded red/green (`TradeScreen.kt:713-714`); white text on fills (`Controls.kt:285`).
- Suggestion: add `C.warn`, keep orange for loss only in this theme, route pivots through `C.up` / `C.down`, use `onColor()`.

### 16. Overlapping chart labels
- [ ] `ui-review/03-analysis-charts.png`: "London" and "New York" print on top of each other (reads "NendYork") in all four mini charts.
- [ ] `ui-review/04-trade-chart.png`: "Weekend" sits under the DLL / MLL pills; the left volume-profile bars run under the PnL pill.
- Suggestion: stagger or drop session labels when they collide (same rule the pills already use).

### 17. Markets list rows
- [ ] `ui-review/02-markets-list.png`: second line reads "Vol 87.7M · OI" with no OI value; 7d and OI 24h show "—" while loading.
- Suggestion: hide "· OI" until there is a value; show a faint placeholder instead of a dash for columns still loading.

### 18. Dashboard repeats itself
- [ ] `ui-review/01-dashboard.png`: Equity appears in the top card and again in the account strip; "Max DD left $198.01"
  and "Room left $198.01" are the same number.
- Suggestion: with one account selected, drop the account strip's Equity and Room left, or collapse the top card.

### 19. Small things
- [ ] `ui-review/08-settings.png`: "About" is second, above Accounts — move it last.
- [ ] `ui-review/09-settings-trading.png`: every section has the same hand icon.
- [ ] `ui-review/05-trade-quickbar.png`: hint "Size = × free margin $354.18 · sent at 2x cross (position's)" is hard to parse;
  same for "2x position's" in `ui-review/06-order-ticket.png`.
- [ ] `ui-review/06-order-ticket.png`: the slider shows "0%" twice (under the track and at the right).
- [ ] `ui-review/07-journal.png`: XYZ100 row shows a grey dot where the venue logo should be; duration "0m".
- [ ] Number formatting: 71 raw `String.format` calls beside `fmtUsd` / `fmtPct`; position "Value" is compact on cards and full in confirms.
- [ ] No accessibility semantics on custom switches and tabs (state is not announced).
