const saves = new Map<number, Promise<void>>();

// A layout write replaces every chart. Build each patch only after the prior write settles.
export async function enqueueDashboardChartSave(id: number, save: () => Promise<void>): Promise<void> {
  const previous = saves.get(id);
  const saving = previous ? previous.then(save, save) : save();
  saves.set(id, saving);
  try {
    await saving;
  } finally {
    if (saves.get(id) === saving) saves.delete(id);
  }
}
