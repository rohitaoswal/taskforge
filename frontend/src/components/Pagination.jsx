export default function Pagination({ page, totalPages, onPageChange }) {
  const lastPage = Math.max(totalPages || 0, 1);
  return (
    <div className="pagination" aria-label="Pagination">
      <button
        type="button"
        className="secondary"
        disabled={page <= 0}
        onClick={() => onPageChange(page - 1)}
      >
        Previous
      </button>
      <span>
        Page {page + 1} of {lastPage}
      </span>
      <button
        type="button"
        className="secondary"
        disabled={page + 1 >= lastPage}
        onClick={() => onPageChange(page + 1)}
      >
        Next
      </button>
    </div>
  );
}
