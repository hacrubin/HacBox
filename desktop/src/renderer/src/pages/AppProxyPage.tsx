import React from 'react'
import { PerAppScopeView } from '@/components/PerAppScopeView'

// Dedicated TUN Mode Per-App Routing Page (independent list & bypass/allowlist direction)
export const AppProxyPage: React.FC<{ embedded?: boolean }> = ({ embedded = false }) => (
  <PerAppScopeView scope="tun" embedded={embedded} />
)
