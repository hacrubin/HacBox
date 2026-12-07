import React, { Suspense } from 'react'
import ReactDOM from 'react-dom/client'
import './theme/tokens.css'

const App = React.lazy(() => import('./App'))
const TrayMenuView = React.lazy(() =>
  import('./components/TrayMenuView').then((m) => ({ default: m.TrayMenuView }))
)

const isTrayPopover = window.location.hash === '#tray'
if (isTrayPopover) {
  document.documentElement.classList.add('hb-tray-mode')
}

ReactDOM.createRoot(document.getElementById('root')!).render(
  <React.StrictMode>
    <Suspense fallback={null}>{isTrayPopover ? <TrayMenuView /> : <App />}</Suspense>
  </React.StrictMode>
)
