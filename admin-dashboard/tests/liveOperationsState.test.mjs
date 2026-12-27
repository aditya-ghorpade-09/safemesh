import test from "node:test";
import assert from "node:assert/strict";
import {
  applyIncidentUpsert,
  buildActiveMapItems,
  findLatestLocationTimestamp,
  mergeLocationUpdate,
  removeIncidentLocations,
} from "../src/lib/liveOperationsState.ts";

function makeIncident(overrides = {}) {
  return {
    id: "inc-1",
    citizen_id: "cit-1",
    status: "active",
    trigger_source: "manual_sos",
    location_status: "live_gps",
    initial_latitude: 12.9716,
    initial_longitude: 77.5946,
    initial_accuracy_meters: 10,
    initial_location_recorded_at: "2026-12-25T12:00:00.000Z",
    emergency_context: null,
    resolved_by: null,
    resolution_note: null,
    triggered_at: "2026-12-25T12:00:00.000Z",
    resolved_at: null,
    created_at: "2026-12-25T12:00:00.000Z",
    updated_at: "2026-12-25T12:00:00.000Z",
    ...overrides,
  };
}

function makeLoc(id, recordedAt, lat, lng, overrides = {}) {
  return {
    id,
    incident_id: "inc-1",
    citizen_id: "cit-1",
    location_source: "live_gps",
    latitude: lat,
    longitude: lng,
    accuracy_meters: 8,
    speed_mps: null,
    heading_degrees: null,
    battery_level: null,
    recorded_at: recordedAt,
    created_at: recordedAt,
    is_initial: false,
    ...overrides,
  };
}

test("displays only active incidents and removes resolved or cancelled incidents immediately", () => {
  const activeInc = makeIncident({ id: "inc-active", status: "active" });
  const resolvedInc = makeIncident({ id: "inc-resolved", status: "resolved" });
  const cancelledInc = makeIncident({ id: "inc-cancelled", status: "cancelled" });

  let activeList = applyIncidentUpsert([], activeInc);
  activeList = applyIncidentUpsert(activeList, resolvedInc);
  activeList = applyIncidentUpsert(activeList, cancelledInc);

  assert.deepEqual(
    activeList.map((i) => i.id),
    ["inc-active"],
  );

  const mapItemsBefore = buildActiveMapItems(
    [activeInc, resolvedInc, cancelledInc],
    {},
  );
  assert.deepEqual(
    mapItemsBefore.map((m) => m.incident.id),
    ["inc-active"],
  );

  // Transition active -> resolved disappears immediately
  activeList = applyIncidentUpsert(activeList, { ...activeInc, status: "resolved" });
  assert.equal(activeList.length, 0);

  // Transition active -> cancelled disappears immediately
  let active2 = applyIncidentUpsert([], makeIncident({ id: "inc-2", status: "active" }));
  active2 = applyIncidentUpsert(active2, makeIncident({ id: "inc-2", status: "cancelled" }));
  assert.equal(active2.length, 0);
});

test("new location_updates move the marker and ignore duplicates or out-of-order regressions", () => {
  const active = makeIncident({ id: "inc-1" });
  let trail = [];

  // Newer fix arrives first
  const fixNewer = makeLoc("loc-2", "2026-12-25T12:00:20.000Z", 12.9725, 77.5955);
  trail = mergeLocationUpdate(trail, fixNewer);
  // Duplicate ID ignored
  trail = mergeLocationUpdate(trail, fixNewer);
  // Delayed older fix arrives after fixNewer -> inserted earlier in trail, must NOT move latest marker back
  const fixOlder = makeLoc("loc-1", "2026-12-25T12:00:10.000Z", 12.9718, 77.5948);
  trail = mergeLocationUpdate(trail, fixOlder);

  assert.equal(trail.length, 2);
  assert.equal(trail[0].id, "loc-1");
  assert.equal(trail[1].id, "loc-2");

  const items = buildActiveMapItems([active], { "inc-1": trail });
  assert.equal(items.length, 1);
  assert.equal(items[0].latestPosition.latitude, 12.9725);
  assert.equal(items[0].latestPosition.longitude, 77.5955);
  assert.equal(findLatestLocationTimestamp(items), "2026-12-25T12:00:20.000Z");

  // Newer live fix moves marker forward
  const fixNewest = makeLoc("loc-3", "2026-12-25T12:00:35.000Z", 12.9735, 77.5965);
  trail = mergeLocationUpdate(trail, fixNewest);
  const itemsAfter = buildActiveMapItems([active], { "inc-1": trail });
  assert.equal(itemsAfter[0].latestPosition.latitude, 12.9735);
  assert.equal(itemsAfter[0].latestPosition.longitude, 77.5965);
  assert.equal(findLatestLocationTimestamp(itemsAfter), "2026-12-25T12:00:35.000Z");

  // Cleanup removes closed incident trail
  const cleaned = removeIncidentLocations({ "inc-1": trail }, "inc-1");
  assert.deepEqual(cleaned, {});
});
