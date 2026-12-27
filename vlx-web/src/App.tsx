import ProbeDetailsPage from './pages/ProbeDetailsPage'
import { Navigate, Route, Routes } from 'react-router-dom'
import SessionShell from './components/SessionShell'
import SessionsPage from './pages/SessionsPage'
import OverviewPage from './pages/OverviewPage'
import LivePage from './pages/LivePage'
import MBeansPage from './pages/MBeansPage'
import TelemetryPage from './pages/TelemetryPage'
import CallTreePage from './pages/CallTreePage'
import HotspotsPage from './pages/HotspotsPage'
import FlamePage from './pages/FlamePage'
import CallTracerPage from './pages/CallTracerPage'
import ComplexityPage from './pages/ComplexityPage'
// Additional CPU views: Call Graph, Outliers, and Method Filters
import CallGraphPage from './pages/CallGraphPage'
import OutliersPage from './pages/OutliersPage'
import MethodFiltersPage from './pages/MethodFiltersPage'
import HeapClassesPage from './pages/HeapClassesPage'
import HeapWalkerPage from './pages/HeapWalkerPage'
import InspectionsPage from './pages/InspectionsPage'
import DominatorsPage from './pages/DominatorsPage'
import LeaksPage from './pages/LeaksPage'
import ObjectPage from './pages/ObjectPage'
import ThreadsPage from './pages/ThreadsPage'
import MonitorsPage from './pages/MonitorsPage'
// Thread dumps: inspect stack traces at a point in time and diff two dumps
import ThreadDumpsPage from './pages/ThreadDumpsPage'
// Probes, exceptions, GC activity, and instrumentation views
import ExceptionsPage from './pages/ExceptionsPage'
import GcPage from './pages/GcPage'
import InstrumentPage from './pages/InstrumentPage'
import ProbesPage from './pages/ProbesPage'
// Request tracing: correlate snapshots across multiple processes by trace ID
import TracePage from './pages/TracePage'
import PerfPage from './pages/PerfPage'
// Snapshot comparison: top-level routes parallel to /s/:id for comparing two or more snapshots
import CompareShell from './components/CompareShell'
import ComparePickPage from './pages/ComparePickPage'
import CompareObjectsPage from './pages/CompareObjectsPage'
import CompareHotspotsPage from './pages/CompareHotspotsPage'
import CompareProbeHotspotsPage from './pages/CompareProbeHotspotsPage'
import CompareProbeTreePage from './pages/CompareProbeTreePage'
import CompareTreePage from './pages/CompareTreePage'
import CompareTelemetryPage from './pages/CompareTelemetryPage'

// Route table following docs/http-api.md section 7. Every view has a dedicated URL
// so direct navigation and page reloads work via Vite history fallback in dev
// and index.html fallback in production.
export default function App() {
  return (
    <Routes>
      <Route path="/" element={<SessionsPage />} />
      <Route path="/perf" element={<PerfPage />} />
      <Route path="/s/:id" element={<SessionShell />}>
        <Route index element={<OverviewPage />} />
        <Route path="telemetry" element={<TelemetryPage />} />
        <Route path="live" element={<LivePage />} />
        <Route path="mbeans" element={<MBeansPage />} />
        <Route path="cpu/tree" element={<CallTreePage kind="cpu" />} />
        <Route path="cpu/hotspots" element={<HotspotsPage kind="cpu" />} />
        <Route path="cpu/flame" element={<FlamePage />} />
        <Route path="cpu/call-tracer" element={<CallTracerPage />} />
        <Route path="cpu/call-tracer/settings" element={<CallTracerPage />} />
        <Route path="cpu/complexity" element={<ComplexityPage />} />
        <Route path="cpu/complexity/configs/new" element={<ComplexityPage />} />
        <Route path="cpu/complexity/configs/:configId/edit" element={<ComplexityPage />} />
        {/* Additional CPU views */}
        <Route path="cpu/graph" element={<CallGraphPage />} />
        <Route path="cpu/outliers" element={<OutliersPage />} />
        <Route path="cpu/filters" element={<MethodFiltersPage />} />
        <Route path="memory/tree" element={<CallTreePage kind="alloc" />} />
        <Route path="memory/hotspots" element={<HotspotsPage kind="alloc" />} />
        <Route path="heap/classes" element={<HeapClassesPage />} />
        <Route path="heap/dominators" element={<DominatorsPage />} />
        {/* Leak suspects; accepts ?oid= to highlight a suspect navigated from Dominator Tree */}
        <Route path="heap/leaks" element={<LeaksPage />} />
        {/* Heap Walker; stores the full selection step chain in ?steps= for reload and sharing */}
        <Route path="heap/walker" element={<HeapWalkerPage />} />
        {/* Inspections; stores the selected inspection ID in ?check= */}
        <Route path="inspections" element={<InspectionsPage />} />
        <Route path="heap/objects/:oid" element={<ObjectPage />} />
        <Route path="threads" element={<ThreadsPage />} />
        {/* Thread dumps; selected dump index and diff pair are stored in the URL */}
        <Route path="threads/dumps" element={<ThreadDumpsPage />} />
        <Route path="monitors" element={<MonitorsPage />} />
        <Route path="probes/grpc" element={<ProbeDetailsPage />} />
        <Route path="probes/class-loading" element={<ProbeDetailsPage />} />
        <Route path="probes/class-loading/settings" element={<ProbeDetailsPage />} />
        <Route path="probes" element={<ProbesPage />} />
        <Route path="trace" element={<TracePage />} />
        <Route path="instrument" element={<InstrumentPage />} />
        {/* Exceptions; disabled by default unless enabled during recording */}
        <Route path="exceptions" element={<ExceptionsPage />} />
        {/* GC activity; individual GC pauses rather than cumulative telemetry curves */}
        <Route path="gc" element={<GcPage />} />
      </Route>
      {/* Snapshot comparison; selected snapshot IDs are stored in the ids query parameter */}
      <Route path="/compare" element={<CompareShell />}>
        <Route index element={<ComparePickPage />} />
        <Route path="objects" element={<CompareObjectsPage />} />
        <Route path="hotspots" element={<CompareHotspotsPage kind="cpu" />} />
        <Route path="alloc-hotspots" element={<CompareHotspotsPage kind="alloc" />} />
        <Route path="tree" element={<CompareTreePage kind="cpu" />} />
        <Route path="alloc-tree" element={<CompareTreePage kind="alloc" />} />
        {/* Probe comparisons: SQL template counts and durations not visible in CPU views */}
        <Route path="probe-hotspots" element={<CompareProbeHotspotsPage />} />
        <Route path="probe-tree" element={<CompareProbeTreePage />} />
        <Route path="telemetry" element={<CompareTelemetryPage />} />
      </Route>
      <Route path="*" element={<Navigate to="/" replace />} />
    </Routes>
  )
}
