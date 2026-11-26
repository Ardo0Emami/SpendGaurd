import { TablePagination } from '@mui/material';

export function Pager({ page, size, total, onPage, onSize }: { page: number; size: number; total: number; onPage: (p: number) => void; onSize?: (s: number) => void }) {
  return (
    <TablePagination
      component="div"
      count={total}
      page={page}
      rowsPerPage={size}
      rowsPerPageOptions={[10, 20, 50, 100]}
      onPageChange={(_e, p) => onPage(p)}
      onRowsPerPageChange={(e) => onSize?.(parseInt(e.target.value, 10))}
      labelRowsPerPage="Rows per page"
    />
  );
}
