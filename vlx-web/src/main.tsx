import React from 'react'
import { createRoot } from 'react-dom/client'
import { BrowserRouter } from 'react-router-dom'
import App from './App'
import { MOCK_ENABLED, installMock } from './mock'
import './styles/global.css'

// Install the mock fetch layer before mounting so no component issues a real request first
if (MOCK_ENABLED) installMock()
document.documentElement.dataset.vlxDataSource = MOCK_ENABLED ? 'mock' : 'api'
document.documentElement.dataset.vlxSourceSha = import.meta.env.VITE_SOURCE_SHA || ''

createRoot(document.getElementById('root')!).render(
  <React.StrictMode>
    <BrowserRouter>
      <App />
    </BrowserRouter>
  </React.StrictMode>,
)
