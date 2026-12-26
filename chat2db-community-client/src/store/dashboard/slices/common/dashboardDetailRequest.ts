export class DashboardDetailRequestOwner {
  private pending?: { id: number };

  get pendingId() {
    return this.pending?.id;
  }

  invalidate() {
    this.pending = undefined;
  }

  async run<T>(id: number, request: () => Promise<T>, commit: (result: T) => void): Promise<void> {
    const pending = { id };
    this.pending = pending;
    try {
      const result = await request();
      if (this.pending === pending) commit(result);
    } finally {
      if (this.pending === pending) this.invalidate();
    }
  }
}
