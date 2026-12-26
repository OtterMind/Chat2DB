import { FC, useEffect, useRef, useState } from 'react';
import { useStyles } from './style';
import { EmptyImage, IconButton, Empty } from '@chat2db/ui';
import i18n from '@/i18n';
import { SquarePlus, Trash2 } from 'lucide-react';
import { useDashboardStore } from '@/store/dashboard/store';
import InfiniteScroll from 'react-infinite-scroll-component';
import { useGlobalStore } from '@/store/global';
import DashboardListFeedback from '../DashboardListFeedback';

interface DashboardMenuListProps {
  dashboardId?: number;
  onSelect?: () => void;
}

const DashboardMenuList: FC<DashboardMenuListProps> = (props) => {
  const { dashboardId, onSelect } = props;
  const { styles, cx } = useStyles();

  const {
    currentDashboard,
    dashboardList,
    dashboardListParams,
    dashboardListStatus,
    deleteDashboard,
    queryDashboardList,
    setSettingDashboard,
    getDashboardById,
  } = useDashboardStore((state) => {
    return {
      currentDashboard: state.currentDashboard,
      dashboardList: state.dashboardList,
      dashboardListParams: state.dashboardListParams,
      dashboardListStatus: state.dashboardListStatus,
      deleteDashboard: state.deleteDashboard,
      queryDashboardList: state.queryDashboardList,
      setSettingDashboard: state.setSettingDashboard,
      getDashboardById: state.getDashboardById,
    };
  });

  const { openUnifiedConfirmationModal } = useGlobalStore((state) => {
    return {
      openUnifiedConfirmationModal: state.openUnifiedConfirmationModal,
    };
  });

  // Optimistically highlight the item immediately without waiting for the API.
  const [selectedId, setSelectedId] = useState<number | undefined>(currentDashboard?.id);
  const selectionRequest = useRef(0);
  const [scrollContainer, setScrollContainer] = useState<HTMLDivElement | null>(null);

  useEffect(() => {
    setSelectedId(currentDashboard?.id);
  }, [currentDashboard?.id]);

  useEffect(() => {
    if (!dashboardList.length) {
      queryDashboardList(dashboardId ? Number(dashboardId) : undefined);
    }
  }, []);

  const handleCreateNewDashboard = () => {
    setSettingDashboard({});
    onSelect?.();
  };

  return (
    <div className={styles.container}>
      <div className={styles.header}>
        <div>{i18n('dashboard.title')}</div>
        <IconButton
          size={{
            boxSize: 24,
            iconSize: 16,
          }}
          onClick={handleCreateNewDashboard}
          icon={SquarePlus}
        />
      </div>
      {dashboardList.length ? (
        <div className={styles.flowWrapper} ref={setScrollContainer}>
          {scrollContainer && (
            <InfiniteScroll
              scrollableTarget={scrollContainer}
              dataLength={dashboardList.length}
              next={queryDashboardList}
              hasMore={!!dashboardListParams.hasNextPage}
              scrollThreshold={'50px'}
              loader={<DashboardListFeedback />}
            >
              {(dashboardList || []).map((t) => {
                return (
                  <div
                    key={t.id}
                    className={cx(styles.dashboardItem, t.id === selectedId && styles.dashboardItemActive)}
                    onClick={() => {
                      if (t.id != null && t.id !== selectedId) {
                        setSelectedId(t.id);
                        const request = ++selectionRequest.current;
                        getDashboardById(t.id).catch(() => {
                          if (request === selectionRequest.current) {
                            setSelectedId(useDashboardStore.getState().currentDashboard?.id);
                          }
                        });
                      }
                      onSelect?.();
                    }}
                  >
                    <div className={styles.dashboardItemTitle}>{t.name}</div>
                    <div
                      className={cx(styles.dashboardItemDelete, 'dashboard-item-delete')}
                      onClick={(e) => {
                        e.stopPropagation();
                        openUnifiedConfirmationModal({
                          title: i18n('common.text.deleteConfirmTitle'),
                          content: i18n('dashboard.delete.confirm'),
                          onOk: async () => {
                            await deleteDashboard(t.id!);
                            const currentId = useDashboardStore.getState().currentDashboard?.id;
                            setSelectedId((selected) => (selected === t.id ? currentId : selected));
                          },
                        });
                      }}
                    >
                      <Trash2 size={14} />
                    </div>
                  </div>
                );
              })}
            </InfiniteScroll>
          )}
        </div>
      ) : dashboardListStatus === 'success' ? (
        <Empty className={styles.empty} image={EmptyImage.ChartList} title={'暂无数据'} />
      ) : (
        <DashboardListFeedback />
      )}
    </div>
  );
};

export default DashboardMenuList;
