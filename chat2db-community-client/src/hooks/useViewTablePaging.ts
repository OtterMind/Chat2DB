import { useCallback, useRef } from 'react';
import type { IExecuteSqlParams, IManageResultData } from '@/typings';
import type { SqlExecutionEvent } from '@/service/sqlExecutionStream';
import useSqlExecutor from './useSqlExecutor';
import {
  createViewTablePagingState,
  getViewTablePagingErrorMessage,
  normalizeViewTablePageResults,
  reduceViewTablePagingEvent,
  type ViewTablePagingState,
} from './viewTablePagingModel';

export default function useViewTablePaging() {
  const requestSequenceRef = useRef<number>();
  const paramsRef = useRef<IExecuteSqlParams>();
  const confirmedResultRef = useRef<IManageResultData>();
  const pagingStateRef = useRef<ViewTablePagingState>();
  const completedResultRef = useRef<IManageResultData>();

  const handleRequestStart = useCallback((requestSequence: number) => {
    requestSequenceRef.current = requestSequence;
    completedResultRef.current = undefined;
    if (paramsRef.current) {
      pagingStateRef.current = createViewTablePagingState(
        requestSequence,
        paramsRef.current,
        confirmedResultRef.current,
      );
    }
  }, []);

  const handleExecutionEvent = useCallback((event: SqlExecutionEvent, requestSequence: number) => {
    if (requestSequenceRef.current !== requestSequence || !pagingStateRef.current) {
      return;
    }

    const transition = reduceViewTablePagingEvent(pagingStateRef.current, event, requestSequence);
    pagingStateRef.current = transition.state;
    if (transition.completedResult) {
      completedResultRef.current = transition.completedResult;
    }
  }, []);

  const { executeSQL, executing, stopExecuteSQL } = useSqlExecutor({
    onExecutionRequestStart: handleRequestStart,
    onExecutionEvent: handleExecutionEvent,
  });

  const executePage = useCallback(
    (params: IExecuteSqlParams, confirmedResult: IManageResultData) => {
      paramsRef.current = params;
      confirmedResultRef.current = confirmedResult;
      return executeSQL(params).then((data) => {
        const streamState = pagingStateRef.current;
        if (streamState?.params === params && streamState.errorMessage) {
          throw new Error(streamState.errorMessage);
        }
        const normalizedData = normalizeViewTablePageResults(data, params);
        const responseError = normalizedData
          .map(getViewTablePagingErrorMessage)
          .find((message): message is string => !!message);
        if (responseError) {
          throw new Error(responseError);
        }
        return normalizedData[0] ?? (streamState?.params === params ? completedResultRef.current : undefined);
      });
    },
    [executeSQL],
  );

  return {
    executing,
    executePage,
    stopExecuteSQL,
  };
}
