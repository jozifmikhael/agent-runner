import { Link, Route, Routes } from 'react-router';
import { StreamIndicator } from './components/StreamIndicator';
import { RunDetailPage } from './pages/RunDetailPage';
import { RunsPage } from './pages/RunsPage';
import styles from './App.module.css';

export function App() {
  return (
    <>
      <header className={styles.header}>
        <Link to="/">agent-runner</Link>
        <StreamIndicator />
      </header>
      <main className={styles.main}>
        <Routes>
          <Route path="/" element={<RunsPage />} />
          <Route path="/runs/:id" element={<RunDetailPage />} />
          <Route path="*" element={<h1>Page not found</h1>} />
        </Routes>
      </main>
    </>
  );
}
