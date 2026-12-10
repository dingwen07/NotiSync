# Android notification sending schedules

Open **Settings → Notifications → Notification sending schedules**. Add any number of recurring
windows, tap a window to edit it, or delete it in the editor. New windows apply to **All apps**.
Use **Advanced: choose apps**, turn off **All apps**, and select apps to limit a rule to those apps.
A rule needs at least one weekday and, when scoped to specific apps, at least one app.

For each Android app, all global rules and rules selecting that app contribute allowed windows.
The app can forward during their union. If no rules apply to an app, it can forward anytime.
Schedules never enable an app or override existing app, channel, ongoing-notification, destination,
or peer suppression filters. The iPhone bridge and incoming notifications are unaffected.

Times use the device's current local timezone, including after a timezone change. Start times are
inclusive and end times exclusive. An overnight window belongs to its start weekday: Sunday
22:00–02:00 includes Monday before 02:00. Matching start and end times allow 24 hours from the
selected start day/time. Overlapping windows simply combine.

Blocked posts are consumed and dropped, including backfill first observed outside a window. A later
reconnect does not replay them; persisted decisions also survive process restarts. Unobserved backfill is eligible only when both its
original post time and the current time fall in allowed windows. Opening a window schedules no replay.
Every outgoing Android notification path checks the current schedule before handing off to the secure
channel, covering deferred ongoing updates and captures that finish processing after a window closes.

Per-key capture history replaces the global reconnect watermark. For new captures, only a send accepted
for at least one recipient enables dismissal tracking; an unrelated later send cannot enable tracking for
a dropped key. Zero-recipient and failed sends can be retried by a live post after listener restart.
Identical live reposts within the same listener and already-observed backfill retain the existing dedup
behavior; this does not add an automatic retry queue.
Already-sent keys retain dismissal eligibility outside windows, including after restart. Removal waits
for pending initial sends before deciding whether a dismissal is needed. Dismissals and actions continue
to work outside windows.

History changes take effect in memory immediately; a serial IO writer persists coalesced snapshots without
blocking listener callbacks. Abrupt process death before persistence can lose a drop or sent decision.
Transport acceptance and the local sent record are not one atomic transaction; acceptance also does not
prove that a peer displayed the notification.
The schedule gate cannot retract an envelope already handed to the channel if the window closes during
sealing or transport. On upgrade, an active post without per-key history at or below the old watermark
retains the old version's no-replay and dismissal behavior. That watermark is only a legacy assumption,
not proof of delivery; known per-key drops always take precedence. Reconnect prunes history for absent
active keys, retaining keys with pending sends or debounced removals until that work completes.
An untracked newer post with changed normalized content resets a reused key's old sent eligibility.
Identical content retains its persisted sent/drop decision even if the post time advances, so a
blocked update cannot replay after restart when a window opens. Android provides no notification
lifetime ID: an update and a new notification reusing the same key and identical content cannot be
distinguished reliably, even with a newer post time. Such a new notification can remain suppressed or
inherit old dismissal eligibility when its removal was missed; conversely, a changed-content update
can lose old dismissal eligibility. The normalized-content signature is a finite hash, so collisions
are also possible. Capture history is removed on genuine source removal.

Rules persist locally in DataStore and are loaded before the notification engine starts. Invalid
rule values are ignored while valid rules in the same decoded list are retained. An unreadable
schedule JSON value loads as no rules; an app with no applicable valid rules can forward anytime.
The editor can save new rules or remove recovered rules normally.

Duplicate valid rule IDs are repaired deterministically on read, preserving every window and avoiding
collisions with existing IDs. Subsequent edits or deletions persist the repaired IDs.
