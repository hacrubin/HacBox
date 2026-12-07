import React from 'react'
import ReactDOM from 'react-dom/client'
import './theme/tokens.css'
import App from './App'
import { TrayMenuView } from './components/TrayMenuView'

const isTrayPopover = window.location.hash === '#tray'
if (isTrayPopover) {
  document.documentElement.classList.add('hb-tray-mode')
}

ReactDOM.createRoot(document.getElementById('root')!).render(
  <React.StrictMode>{isTrayPopover ? <TrayMenuView /> : <App />}</React.StrictMode>
)
