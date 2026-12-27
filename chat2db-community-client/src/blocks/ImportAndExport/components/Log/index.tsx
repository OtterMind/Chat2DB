import {
  memo,
  useCallback,
  useEffect,
  useLayoutEffect,
  useRef,
  useState,
  UIEvent,
  WheelEvent,
} from 'react';
import { useSize } from 'ahooks';
import VirtualList, { type ListRef } from 'rc-virtual-list';
import { useStyles } from './style';
import { Progress, Spin } from 'antd';
import importExportServices from '@/service/importExport';
import { ImportExportTaskDetails, ImportExportTaskEvent } from '@/typings/importExport';
import { ImportExportTaskStatus } from '@/constants/importExport';
import i18n from '@/i18n';
import { useImportExportStore } from '@/store/importExport';
import {
  ACTIVE_TASK_POLL_INTERVAL,
  FAILED_TASK_POLL_INTERVAL,
  mergeTaskEvents,
  TASK_EVENT_INITIAL_PAGE_SIZE,
  TASK_EVENT_PAGE_SIZE,
} from '@/store/importExport/taskCenterUtils';
import { getTaskEventPollDelay } from './pollSchedule';
import { ConsoleOutputEmpty, ConsoleOutputMessageLine } from '@/components/ConsoleOutput';
import { formatTaskEventMessage, shouldDisplayTaskEvent } from './eventMessage';
import { buildTaskProgressSummary, formatEta, formatRowsPerSecond } from '@/blocks/ImportAndExport/utils/taskArtifacts';

interface IProps {
  className?: string;
  taskId: number;
  onTaskChange?: (taskDetails: ImportExportTaskDetails) => void;
}

interface ScrollRestore {
  anchorSequence: number;
  scrollTop: number;
}

const Log = (props: IProps) => {
  const { taskId } = props;
  const { styles } = useStyles();
  const [taskDetails, setTaskDetails] = useState<ImportExportTaskDetails>();
  const [events, setEvents] = useState<ImportExportTaskEvent[]>([]);
  const [initialLoading, setInitialLoading] = useState(true);
  const [loadingOlder, setLoadingOlder] = useState(false);
  const [followLatest, setFollowLatest] = useState(true);
  const [progressLoadFailed, setProgressLoadFailed] = useState(false);
  const [eventsLoadFailed, setEventsLoadFailed] = useState(false);
  const onTaskChangeRef = useRef(props.onTaskChange);
  const viewportContainerRef = useRef<HTMLDivElement>(null);
  const virtualListRef = useRef<ListRef>(null);
  const eventsRef = useRef<ImportExportTaskEvent[]>([]);
  const hasOlderEventsRef = useRef(false);
  const loadingOlderRef = useRef(false);
  const taskGenerationRef = useRef(0);
  const scrollRestoreRef = useRef<ScrollRestore>();
  const viewportSize = useSize(viewportContainerRef);
  const { getTaskList } = useImportExportStore((state) => {
    return {
      getTaskList: state.getTaskList,
    };
  });

  useEffect(() => {
    onTaskChangeRef.current = props.onTaskChange;
  }, [props.onTaskChange]);

  useEffect(() => {
    let active = true;
    const generation = ++taskGenerationRef.current;
    let latestSequence = 0;
    let timer: ReturnType<typeof setTimeout> | undefined;
    setTaskDetails(undefined);
    setEvents([]);
    eventsRef.current = [];
    hasOlderEventsRef.current = false;
    loadingOlderRef.current = false;
    scrollRestoreRef.current = undefined;
    setInitialLoading(true);
    setLoadingOlder(false);
    setFollowLatest(true);
    setProgressLoadFailed(false);
    setEventsLoadFailed(false);

    const updateEvents = (incomingEvents: ImportExportTaskEvent[]) => {
      if (!incomingEvents.length) return;
      setEvents((currentEvents) => {
        const mergedEvents = mergeTaskEvents(currentEvents, incomingEvents);
        eventsRef.current = mergedEvents;
        return mergedEvents;
      });
    };

    const loadTaskDetails = async () => {
      const details = await importExportServices.getTaskDetails({ taskId });
      // A task that is no longer visible can return a successful response without data.
      if (!details) throw new Error('Task details unavailable');
      return details;
    };

    const poll = async () => {
      let details: ImportExportTaskDetails;
      try {
        details = await loadTaskDetails();
      } catch {
        if (!active) return;
        setProgressLoadFailed(true);
        timer = setTimeout(poll, FAILED_TASK_POLL_INTERVAL);
        return;
      }
      if (!active) return;

      setProgressLoadFailed(false);
      setTaskDetails(details);
      onTaskChangeRef.current?.(details);

      let newEvents: ImportExportTaskEvent[] = [];
      let eventsLoaded = true;
      try {
        newEvents = await importExportServices.getTaskEvents({
          taskId,
          afterSequence: latestSequence,
          limit: TASK_EVENT_PAGE_SIZE,
        });
      } catch {
        eventsLoaded = false;
      }
      if (!active) return;

      setEventsLoadFailed(!eventsLoaded);
      if (eventsLoaded && newEvents.length) {
        latestSequence = Math.max(latestSequence, ...newEvents.map((event) => event.sequence));
        updateEvents(newEvents);
      }

      const hasMoreNewEvents = eventsLoaded && newEvents.length === TASK_EVENT_PAGE_SIZE;
      const pollDelay = getTaskEventPollDelay(details.status, eventsLoaded, hasMoreNewEvents);
      if (pollDelay !== null) {
        timer = setTimeout(poll, pollDelay);
        return;
      }
      getTaskList();
    };

    const initialize = async () => {
      try {
        const [details, latestEvents] = await Promise.all([
          loadTaskDetails(),
          importExportServices.getTaskEvents({ taskId, limit: TASK_EVENT_INITIAL_PAGE_SIZE }),
        ]);
        if (!active) return;

        const initialEvents = mergeTaskEvents([], latestEvents);
        latestSequence = initialEvents.at(-1)?.sequence || 0;
        eventsRef.current = initialEvents;
        hasOlderEventsRef.current = (initialEvents[0]?.sequence || 0) > 1;
        setTaskDetails(details);
        setEvents(initialEvents);
        setEventsLoadFailed(false);
        setInitialLoading(false);
        onTaskChangeRef.current?.(details);

        timer = setTimeout(poll, ACTIVE_TASK_POLL_INTERVAL);
      } catch {
        if (!active) return;
        setEventsLoadFailed(true);
        timer = setTimeout(initialize, FAILED_TASK_POLL_INTERVAL);
      }
    };

    initialize();
    return () => {
      active = false;
      if (taskGenerationRef.current === generation) taskGenerationRef.current += 1;
      if (timer) clearTimeout(timer);
    };
  }, [getTaskList, taskId]);

  const loadOlderEvents = useCallback(async () => {
    const currentEvents = eventsRef.current;
    const earliestSequence = currentEvents[0]?.sequence;
    if (!earliestSequence || !hasOlderEventsRef.current || loadingOlderRef.current) return;

    const generation = taskGenerationRef.current;
    loadingOlderRef.current = true;
    setLoadingOlder(true);
    setFollowLatest(false);
    try {
      const olderEvents = await importExportServices.getTaskEvents({
        taskId,
        beforeSequence: earliestSequence,
        limit: TASK_EVENT_PAGE_SIZE,
      });
      if (generation !== taskGenerationRef.current) return;

      setEventsLoadFailed(false);
      hasOlderEventsRef.current = (olderEvents[0]?.sequence || 0) > 1;
      if (!olderEvents.length) {
        loadingOlderRef.current = false;
        setLoadingOlder(false);
        return;
      }

      const scrollInfo = virtualListRef.current?.getScrollInfo();
      if (scrollInfo) {
        scrollRestoreRef.current = {
          anchorSequence: currentEvents.find(shouldDisplayTaskEvent)?.sequence ?? earliestSequence,
          scrollTop: scrollInfo.y,
        };
      }
      setEvents((existingEvents) => {
        const mergedEvents = mergeTaskEvents(existingEvents, olderEvents);
        eventsRef.current = mergedEvents;
        return mergedEvents;
      });
    } catch {
      if (generation !== taskGenerationRef.current) return;
      setEventsLoadFailed(true);
      loadingOlderRef.current = false;
      setLoadingOlder(false);
    }
  }, [taskId]);

  useLayoutEffect(() => {
    const scrollRestore = scrollRestoreRef.current;
    const virtualList = virtualListRef.current;
    if (!virtualList) return;

    if (scrollRestore) {
      virtualList.scrollTo({
        key: scrollRestore.anchorSequence,
        align: 'top',
        offset: scrollRestore.scrollTop,
      });
      scrollRestoreRef.current = undefined;
      loadingOlderRef.current = false;
      setLoadingOlder(false);
      return;
    }

    if (followLatest && events.length) {
      const latestVisible = events.filter(shouldDisplayTaskEvent).at(-1);
      if (latestVisible) virtualList.scrollTo({ key: latestVisible.sequence, align: 'bottom' });
    }
  }, [events, followLatest, viewportSize?.height]);

  const handleScroll = useCallback(
    (event: UIEvent<HTMLDivElement>) => {
      const viewport = event.currentTarget;
      setFollowLatest(viewport.scrollHeight - viewport.scrollTop - viewport.clientHeight <= 24);
      if (viewport.scrollTop <= 32) loadOlderEvents();
    },
    [loadOlderEvents],
  );

  const handleWheel = useCallback(
    (event: WheelEvent<HTMLDivElement>) => {
      const scrollTop = virtualListRef.current?.getScrollInfo().y || 0;
      if (event.deltaY < 0 && scrollTop <= 32) loadOlderEvents();
    },
    [loadOlderEvents],
  );

  if (initialLoading || !taskDetails) {
    return (
      <div className={styles.loading}>
        <Spin size="large" />
        <span>{eventsLoadFailed ? i18n('workspace.task.events.loadFailed') : i18n('common.text.loading')}</span>
      </div>
    );
  }

  const fallbackErrorEvent: ImportExportTaskEvent[] =
    !events.length && taskDetails.errorMessage
      ? [
          {
            eventId: -1,
            taskId,
            sequence: -1,
            level: 'ERROR',
            code: taskDetails.errorCode || ImportExportTaskStatus.FAILED,
            message: taskDetails.errorMessage,
            createdAt: taskDetails.finishedAt || taskDetails.updatedAt || taskDetails.createdAt,
          },
        ]
      : [];
  const visibleEvents = (events.length ? events : fallbackErrorEvent).filter(shouldDisplayTaskEvent);
  const progress =
    taskDetails.status === ImportExportTaskStatus.SUCCESS
      ? 100
      : Math.min(100, Math.max(0, Number(taskDetails.progress) || 0));
  // Structured counters win; legacy tasks fall back to the import checkpoint and timestamps.
  // Nothing is scraped out of the log text.
  const progressSummary = buildTaskProgressSummary({
    processedRows: taskDetails.processedRows,
    totalRows: taskDetails.totalRows,
    rowsPerSecond: taskDetails.rowsPerSecond,
    etaSeconds: taskDetails.etaSeconds,
    checkpointJson: taskDetails.checkpointJson,
    startedAt: taskDetails.startedAt,
    finishedAt: taskDetails.finishedAt,
    status: taskDetails.status,
    now: Date.now(),
  });
  const progressStatus =
    taskDetails.status === ImportExportTaskStatus.SUCCESS
      ? 'success'
      : taskDetails.status === ImportExportTaskStatus.FAILED
      ? 'exception'
      : taskDetails.status === ImportExportTaskStatus.RUNNING && !progressLoadFailed
      ? 'active'
      : 'normal';
  return (
    <div className={styles.log}>
      {loadingOlder && (
        <div className={styles.olderLoading}>
          <Spin size="small" />
          <span>{i18n('common.text.loading')}</span>
        </div>
      )}
      <div className={styles.eventConsole} onWheel={handleWheel}>
        <div className={styles.virtualListContainer} ref={viewportContainerRef}>
          {!!visibleEvents.length && (
            <VirtualList
              ref={virtualListRef}
              className={styles.virtualList}
              data={visibleEvents}
              height={Math.max(1, Math.round(viewportSize?.height || 1))}
              itemHeight={20}
              itemKey="sequence"
              onScroll={handleScroll}
              showScrollBar="optional"
            >
              {(event) => (
                <ConsoleOutputMessageLine
                  className={styles.virtualListItem}
                  timestamp={event.createdAt}
                  level={event.level}
                  message={formatTaskEventMessage(event, i18n, taskDetails.type)}
                />
              )}
            </VirtualList>
          )}
          {!visibleEvents.length && eventsLoadFailed && (
            <ConsoleOutputEmpty>{i18n('workspace.task.events.loadFailed')}</ConsoleOutputEmpty>
          )}
          {!visibleEvents.length && !eventsLoadFailed && (
            <ConsoleOutputEmpty>{i18n('workspace.task.events.empty')}</ConsoleOutputEmpty>
          )}
        </div>
        {!!visibleEvents.length && eventsLoadFailed && (
          <div className={styles.loadFailed}>{i18n('workspace.task.events.loadFailed')}</div>
        )}
      </div>
      <div className={styles.progressPanel}>
        <div className={styles.progressHeader}>
          <Progress
            className={styles.progressBar}
            percent={progress}
            showInfo={false}
            size="small"
            status={progressStatus}
          />
          <span className={styles.progressValue} data-status={taskDetails.status}>
            {progress}%
          </span>
        </div>
        {progressLoadFailed && (
          <div role="status" className={styles.progressSummary}>
            {i18n('workspace.task.progress.loadFailed')}
          </div>
        )}
        {!progressLoadFailed && progressSummary && (
          <div className={styles.progressSummary}>
            {progressSummary.totalRows !== null
              ? i18n(
                  'workspace.task.progress.rowsOfTotal',
                  progressSummary.processedRows,
                  progressSummary.totalRows,
                )
              : i18n('workspace.task.progress.rows', progressSummary.processedRows)}
            {progressSummary.rowsPerSecond !== null &&
              ` · ${i18n('workspace.task.progress.rate', formatRowsPerSecond(progressSummary.rowsPerSecond))}`}
            {progressSummary.etaSeconds !== null && progressSummary.etaSeconds > 0 &&
              ` · ${i18n('workspace.task.progress.eta', formatEta(progressSummary.etaSeconds))}`}
          </div>
        )}
      </div>
    </div>
  );
};

export default memo(Log);
