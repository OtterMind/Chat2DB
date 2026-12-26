import type { IDashboardItem } from '@/typings';

type SavedLayout = Pick<IDashboardItem, 'chartIds' | 'schema'>;
type PendingDetail = { id: number; layout?: SavedLayout };

export class DashboardDetailRequestOwner {
  private pending?: PendingDetail;

  get pendingId() {
    return this.pending?.id;
  }

  invalidate() {
    this.pending = undefined;
  }

  recordSavedLayout({ id, chartIds, schema }: IDashboardItem) {
    if (this.pending && this.pending.id === id) {
      this.pending.layout = { chartIds, schema };
    }
  }

  async run<T>(
    id: number,
    request: () => Promise<T>,
    commit: (result: T, layout?: SavedLayout) => void,
  ): Promise<void> {
    const pending: PendingDetail = { id };
    this.pending = pending;
    try {
      const result = await request();
      if (this.pending === pending) commit(result, pending.layout);
    } finally {
      if (this.pending === pending) this.invalidate();
    }
  }
}
