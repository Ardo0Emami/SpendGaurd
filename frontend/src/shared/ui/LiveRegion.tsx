import { visuallyHidden } from './states';
import { useAppSelector } from '@/shared/api/store';

export function LiveRegion() {
  const { announcement, seq } = useAppSelector((s) => s.ui);
  return (
    <div aria-live="polite" aria-atomic="true" role="status" style={visuallyHidden as React.CSSProperties} data-seq={seq}>
      {announcement}
    </div>
  );
}
