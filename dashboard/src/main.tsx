import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { BrowserRouter } from 'react-router';
import { App } from './App';
import { createClient } from './api/client';
import { RunsProvider, browserStream } from './state/RunsProvider';
import './tokens.css';

const client = createClient();
const root = document.getElementById('root');
if (root === null) throw new Error('Missing #root element');

createRoot(root).render(
  <StrictMode>
    <BrowserRouter>
      <RunsProvider client={client} createStream={browserStream}>
        <App />
      </RunsProvider>
    </BrowserRouter>
  </StrictMode>,
);
