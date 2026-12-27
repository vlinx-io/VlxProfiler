import { Link } from 'react-router-dom'
import { VIEW_FILTER_MODES } from '../api/types'
import { useQueryState } from '../hooks/useQueryState'
import { Field, Select } from './common'
import { parseFilters } from './methodFilters'

/**
 * Right half of the view toolbar: view-level filter input paired with the active method filter status.
 *
 * Placed side by side to make the distinction clear: the view filter only controls which rows
 * are displayed without changing any numbers, whereas method filters reshape the call tree itself
 * (collapsing compact frameworks into single nodes).
 */
export default function ViewFilterBar({
  sessionId,
  filters,
  placeholder = 'Filter method name',
}: {
  sessionId: string
  filters: string
  placeholder?: string
}) {
  const [view, setView] = useQueryState('view', '')
  const [viewMode, setViewMode] = useQueryState('viewMode', 'contains')
  const rules = parseFilters(filters)

  return (
    <>
      <Field label="View Filter">
        <Select value={viewMode} onChange={setViewMode} options={VIEW_FILTER_MODES} />
        <input
          type="search"
          value={view}
          placeholder={placeholder}
          style={{ width: 190 }}
          onChange={(e) => setView(e.target.value)}
        />
      </Field>
      {view !== '' && (
        <button className="btn ghost" onClick={() => setView('')}>
          Clear
        </button>
      )}
      <span className="spacer" />
      <Link
        to={`/s/${sessionId}/cpu/filters${filters ? `?filters=${encodeURIComponent(filters)}` : ''}`}
        className="chip"
        style={{ textDecoration: 'none' }}
        title="Method filters reshape the call tree itself and are separate from the view filter on the left"
      >
        Method Filters: {rules.length === 0 ? 'None' : `${rules.length} ${rules.length === 1 ? 'rule' : 'rules'}`}
      </Link>
    </>
  )
}
