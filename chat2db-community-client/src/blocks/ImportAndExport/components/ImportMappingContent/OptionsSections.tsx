import type { CollapseProps } from 'antd';
import { useStyles } from './style';

interface Props {
  items: CollapseProps['items'];
  fillHeight?: boolean;
}

export default function OptionsSections({ items, fillHeight = false }: Props) {
  const { styles, cx } = useStyles();
  return (
    <div className={cx(styles.sections, fillHeight && styles.fillSections)}>
      {(items ?? []).map((item) =>
        item ? (
          <section key={String(item.key)} className={styles.sectionBlock}>
            <div className={styles.sectionHeading}>{item.label}</div>
            <div className={styles.sectionBody}>{item.children}</div>
          </section>
        ) : null,
      )}
    </div>
  );
}
