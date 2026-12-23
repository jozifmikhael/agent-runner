import { Link, NavLink, Route, Routes } from 'react-router';
import { ApprovalsLink } from './components/ApprovalsLink';
import { StreamIndicator } from './components/StreamIndicator';
import { ApprovalsPage } from './pages/ApprovalsPage';
import { OverviewPage } from './pages/OverviewPage';
import { RunDetailPage } from './pages/RunDetailPage';
import { RunsPage } from './pages/RunsPage';
import styles from './App.module.css';

export function App() {
  return (
    <>
      <header className={styles.header}>
        <Link to="/" className={styles.brand}>
          agent-runner
        </Link>
        <nav aria-label="Main" className={styles.nav}>
          <NavLink to="/overview">Overview</NavLink>
          <NavLink to="/" end>
            Runs
          </NavLink>
          <ApprovalsLink />
        </nav>
        <StreamIndicator />
      </header>
      <main className={styles.main}>
        <Routes>
          <Route path="/" element={<RunsPage />} />
          <Route path="/overview" element={<OverviewPage />} />
          <Route path="/approvals" element={<ApprovalsPage />} />
          <Route path="/runs/:id" element={<RunDetailPage />} />
          <Route path="*" element={<h1>Page not found</h1>} />
        </Routes>
      </main>
    </>
  );
}
