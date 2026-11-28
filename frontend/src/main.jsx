import React from 'react';
import { createRoot } from 'react-dom/client';
import VoiceAgentPage from './VoiceAgentPage.jsx';
import './agent.css';

createRoot(document.getElementById('root')).render(
  <React.StrictMode>
    <VoiceAgentPage />
  </React.StrictMode>,
);
