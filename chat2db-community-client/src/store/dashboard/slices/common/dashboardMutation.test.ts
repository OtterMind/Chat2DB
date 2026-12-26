import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
  createDashboardChartDeleter,
  isDashboardMutationCurrent,
  resolveDashboardMutationState,
} from './dashboardMutation';
import type { IDashboardItem } from '@/typings';

const dashboardA = {
  id: 1,
  name: 'Dashboard A',
  description: 'original A',
  chartIds: [10, 20],
  schema: JSON.stringify([
    { i: '10', x: 0, y: 0, w: 6, h: 4 },
    { i: '20', x: 6, y: 0, w: 6, h: 4 },
  ]),
};
const dashboardB = { id: 2, name: 'Dashboard B', description: 'active B', chartIds: [30], schema: '[]' };

const delayedUpdateState = resolveDashboardMutationState(
  dashboardB,
  [dashboardA, dashboardB],
  { ...dashboardA, name: 'Dashboard A saved' },
);
assert.deepEqual(
  delayedUpdateState.currentDashboard,
  dashboardB,
  'a delayed update for A must not replace the newly selected dashboard B',
);
assert.equal(delayedUpdateState.dashboardList[0].name, 'Dashboard A saved');
assert.equal(isDashboardMutationCurrent(dashboardB, dashboardA), false);
assert.equal(isDashboardMutationCurrent(dashboardA, dashboardA), true);

const currentUpdateState = resolveDashboardMutationState(
  { ...dashboardA, description: 'newer local description' },
  [dashboardA, dashboardB],
  { id: 1, name: 'Dashboard A saved' },
);
assert.deepEqual(currentUpdateState.currentDashboard, {
  ...dashboardA,
  name: 'Dashboard A saved',
  description: 'newer local description',
});

test('a failed deletion does not remove the chart from a concurrent successful save', async () => {
  const saves: IDashboardItem[] = [];
  const remove = createDashboardChartDeleter({
    current: () => dashboardA,
    remove: async (chartId) => {
      if (chartId === 10) throw new Error('delete failed');
    },
    publish: () => undefined,
    save: async (patch) => saves.push(patch),
  });
  await Promise.all([assert.rejects(remove(10), /delete failed/), remove(20)]);
  assert.deepEqual(saves, [{ id: 1, chartIds: [10], schema: JSON.stringify([{ i: '10', x: 0, y: 0, w: 6, h: 4 }]) }]);
});

test('a failed save is reported without blocking later saves or dropping confirmed deletions', async () => {
  const saves: IDashboardItem[] = [];
  const remove = createDashboardChartDeleter({
    current: () => dashboardA,
    remove: async () => undefined,
    publish: () => undefined,
    save: async (patch) => {
      saves.push(patch);
      if (saves.length === 1) throw new Error('save failed');
    },
  });
  await Promise.all([assert.rejects(remove(10), /save failed/), remove(20)]);
  assert.deepEqual(saves[1], { id: 1, chartIds: [], schema: '[]' });
});

test('deleting after a rename keeps the latest dashboard fields and skips missing owners', async () => {
  let selected: IDashboardItem | null = dashboardA;
  const saves: IDashboardItem[] = [];
  const remove = createDashboardChartDeleter({
    current: () => selected,
    remove: async () => undefined,
    publish: (patch) => {
      selected = { ...selected, ...patch };
    },
    save: async (patch) => saves.push(patch),
  });
  const deletion = remove(10);
  selected = { ...dashboardA, name: 'New name', chartIds: [10, 20, 30] };
  await deletion;
  assert.equal(selected.name, 'New name');
  assert.deepEqual(selected.chartIds, [20, 30]);
  assert.equal(saves[0].name, undefined);
  selected = null;
  await remove(20);
  assert.equal(saves.length, 1);
});

const listWithoutMutationId = [dashboardA, dashboardB];
assert.equal(
  resolveDashboardMutationState(dashboardB, listWithoutMutationId, { name: 'unsaved' }).dashboardList,
  listWithoutMutationId,
);

console.log('Dashboard mutation ownership tests passed');
