import {
  useMemo,
  useState,
  useRef,
  useContext,
  forwardRef,
  ForwardedRef,
  useImperativeHandle,
} from 'react';
import classnames from 'classnames';
import { Table, Input, Select, Button } from 'antd';
import { staticMessage } from '@chat2db/ui';
import { v4 as uuidv4 } from 'uuid';
import { Context } from '../index';
import { IColumnItemNew, IIndexIncludeColumnItem } from '@/typings';
import { DatabaseCapability } from '@/constants';
import { isDatabaseCapabilitySupported } from '@/utils/databaseJudgments';
import i18n from '@/i18n';
import { getIndexPartError, getIndexParts, isArrayExpression, selectIndexColumn } from '../IndexList/indexParts';
import Iconfont from '@/components/Iconfont';
import { useStyles } from '../ColumnList/style';

interface IProps {
  includedColumnList: IIndexIncludeColumnItem[];
  allowExpressions: boolean;
}

const createInitialData = () => {
  return {
    key: uuidv4(),
    ascOrDesc: null, // ascending or descending order
    cardinality: null, // base
    collation: null, // sorting rules
    columnName: null, // Listed
    comment: null, // Comments
    filterCondition: null, // filter conditions
    indexName: null, // index name
    indexQualifier: null, // index qualifier
    nonUnique: null, // unique?
    ordinalPosition: null, // location
    schemaName: null, // mode name
    type: null, // type
    pages: null, // Pages

    databaseName: null, // database name
    tableName: null, // table name
  };
};

export interface IIncludeColRef {
  getIncludeColInfo: () => IIndexIncludeColumnItem[] | null;
}

const IncludeCol = forwardRef((props: IProps, ref: ForwardedRef<IIncludeColRef>) => {
  const { includedColumnList, allowExpressions } = props;
  const { styles } = useStyles();
  const {
    columnListRef,
    databaseSupportField: { supportMultiValuedIndexes },
    databaseBaseInfo: { databaseType },
  } = useContext(Context);
  const [dataSource, setDataSource] = useState<IIndexIncludeColumnItem[]>(() =>
    includedColumnList.length ? includedColumnList.map((part) => ({ ...part, key: uuidv4() })) : [createInitialData()],
  );
  const [editingKey, setEditingKey] = useState<string | null>(null);
  const isEditing = (record: IIndexIncludeColumnItem) => record.key === editingKey;
  const tableRef = useRef<HTMLDivElement>(null);

  const columnList: IColumnItemNew[] = useMemo(() => {
    const columnListInfo = columnListRef.current?.getColumnListInfo()?.filter((i) => i.name !== null);
    return columnListInfo || [];
  }, []);

  const updatePart = (record: IIndexIncludeColumnItem, changes: Partial<IIndexIncludeColumnItem>) => {
    setEditingKey(record.key!);
    setDataSource((rows) => rows.map((row) => (row.key === record.key ? { ...row, ...changes } : row)));
  };

  const addData = () => {
    const newData = createInitialData();
    setDataSource([...dataSource, newData]);
    setEditingKey(newData.key);
    setTimeout(() => {
      tableRef.current?.scrollTo({
        top: 999999999,
      });
    }, 0);
  };

  const deleteData = (record) => {
    setDataSource(dataSource.filter((i) => i.key !== record.key));
  };

  const columns = [
    {
      title: i18n('editTable.label.index'),
      dataIndex: 'index',
      width: '50px',
      align: 'center',
      render: (text: string, record: IIndexIncludeColumnItem) => {
        return dataSource.findIndex((i) => i.key === record.key) + 1;
      },
    },
    {
      title: allowExpressions ? i18n('editTable.label.value') : i18n('editTable.label.columnName'),
      dataIndex: 'columnName',
      render: (text: string, record: IIndexIncludeColumnItem) => {
        if (!isEditing(record)) {
          return (
            <div className={styles.editableCell} onClick={() => setEditingKey(record.key!)}>
              {record.expression ?? text}
            </div>
          );
        }
        return record.expression != null ? (
          <Input
            value={record.expression}
            disabled={!allowExpressions}
            placeholder={supportMultiValuedIndexes ? 'CAST(tags AS UNSIGNED ARRAY)' : 'LOWER(email)'}
            onChange={({ target: { value } }) =>
              updatePart(record, { expression: value, ascOrDesc: isArrayExpression(value) ? null : record.ascOrDesc })
            }
          />
        ) : (
          <Select
            style={{ width: '100%' }}
            value={record.columnName}
            options={columnList.map((i) => ({ label: i.name, value: i.name }))}
            onChange={(columnName) => updatePart(record, selectIndexColumn(record, columnName))}
          />
        );
      },
    },
    {
      title: i18n('editTable.label.order'),
      dataIndex: 'ascOrDesc',
      width: '110px',
      render: (text: string, record: IIndexIncludeColumnItem) => {
        if (isArrayExpression(record.expression)) return null;
        return isEditing(record) ? (
          <Select
            style={{ width: '100%' }}
            value={text}
            allowClear
            options={[
              { label: 'ASC', value: 'ASC' },
              { label: 'DESC', value: 'DESC' },
            ]}
            onChange={(ascOrDesc) => updatePart(record, { ascOrDesc: ascOrDesc ?? null })}
          />
        ) : (
          <div className={styles.editableCell} onClick={() => setEditingKey(record.key!)}>
            {text}
          </div>
        );
      },
    },
    {
      width: '40px',
      render: (text: string, record: IIndexIncludeColumnItem) => {
        return (
          <div
            className={styles.operationBar}
            onClick={() => {
              deleteData(record);
            }}
          >
            <div className={styles.deleteIconBox}>
              <Iconfont code="&#xe64e;" />
            </div>
          </div>
        );
      },
    },
  ];
  if (allowExpressions) {
    columns.splice(1, 0, {
      title: i18n('editTable.label.indexType'),
      dataIndex: 'expression',
      width: '130px',
      render: (text: string, record: IIndexIncludeColumnItem) => (
        <Select
          style={{ width: '100%' }}
          value={text != null ? 'expression' : 'column'}
          options={[
            { label: i18n('editTable.label.columnName'), value: 'column' },
            { label: i18n('editTable.label.expression'), value: 'expression' },
          ]}
          onChange={(type) =>
            updatePart(record, {
              columnName: null,
              expression: type === 'expression' ? '' : null,
              subPart: null,
              ascOrDesc: null,
            })
          }
        />
      ),
    });
  }
  // sqlLite Add sorting rules
  if (isDatabaseCapabilitySupported(databaseType, DatabaseCapability.TABLE_EDITOR_INCLUDE_COLLATION)) {
    columns.splice(2, 0, {
      title: i18n('editTable.label.collation'),
      dataIndex: 'collation',
      render: (text: string, record: IIndexIncludeColumnItem) => {
        const editable = isEditing(record);
        return editable ? (
          <Select
            style={{ width: '100%' }}
            value={text}
            options={[
              { label: 'BINARY', value: 'BINARY' },
              { label: 'NOCASE', value: 'NOCASE' },
              { label: 'RTRIM', value: 'RTRIM' },
            ]}
            onChange={(collation) => updatePart(record, { collation })}
          />
        ) : (
          <div className={styles.editableCell} onClick={() => setEditingKey(record.key!)}>
            {text}
          </div>
        );
      },
    });
  }

  const getIncludeColInfo = () => {
    const error = getIndexPartError(dataSource, allowExpressions, supportMultiValuedIndexes);
    if (error) {
      staticMessage.error(i18n(error));
      return null;
    }
    return getIndexParts(dataSource);
  };

  useImperativeHandle(ref, () => ({
    getIncludeColInfo,
  }));

  return (
    <div className={classnames(styles.container)}>
      <div className={styles.containerHeader}>
        <Button onClick={addData}>{i18n('editTable.button.add')}</Button>
        {/* <Button onClick={deleteData}>{i18n('editTable.button.delete')}</Button> */}
      </div>
      <div className={styles.formBox}>
        <Table
          ref={tableRef as any}
          style={{
            maxHeight: '100%',
            overflow: 'auto',
          }}
          sticky
          pagination={false}
          rowKey="key"
          columns={columns as any}
          dataSource={dataSource}
          scroll={{ x: '100%', y: 500 }}
        />
      </div>
    </div>
  );
});

export default IncludeCol;
