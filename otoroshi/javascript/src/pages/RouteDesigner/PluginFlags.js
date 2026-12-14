import React, { useState } from 'react';

// whether the flags of a plugin are shown in the edit panel of the designer, the same for every plugin
const SHOW_FLAGS_KEY = 'io.otoroshi.next.designer.showPluginFlags';

// the icons of the flags of otoroshi (see NgPluginFlag), the flags a plugin defines for itself get the default one
const FLAG_ICONS = {
  ExpressionLanguage: 'fa-dollar-sign',
  RequestBodyInMemory: 'fa-file-import',
  ResponseBodyInMemory: 'fa-file-export',
  ExternalCalls: 'fa-globe',
  DatastoreAccess: 'fa-database',
  LocalState: 'fa-server',
  CpuIntensive: 'fa-microchip',
};

const flagIcon = (flag) => FLAG_ICONS[flag.name] || 'fa-flag';

const flagTitle = (flag) => `${flag.label}: ${flag.description}`;

export function PluginFlagIcons({ flags, className = '' }) {
  if (!flags || flags.length === 0) return null;

  return (
    <span className={`plugin-flag-icons ${className}`}>
      {flags.map((flag) => (
        <i key={flag.name} className={`fas ${flagIcon(flag)}`} title={flagTitle(flag)} />
      ))}
    </span>
  );
}

export function PluginFlagsDetails({ flags }) {
  if (!flags || flags.length === 0) return null;

  return (
    <div className="plugin-flags-details">
      {flags.map((flag) => (
        <div key={flag.name} className="plugin-flag-detail">
          <span className="badge bg-secondary plugin-flag-badge">
            <i className={`fas ${flagIcon(flag)} me-1`} />
            {flag.label}
          </span>
          <span className="plugin-flag-description">{flag.description}</span>
        </div>
      ))}
    </div>
  );
}

export function PluginFlagsSection({ flags }) {
  const [open, setOpen] = useState(
    () => (window.localStorage.getItem(SHOW_FLAGS_KEY) || 'true') === 'true'
  );

  if (!flags || flags.length === 0) return null;

  const toggle = () => {
    window.localStorage.setItem(SHOW_FLAGS_KEY, String(!open));
    setOpen(!open);
  };

  return (
    <div className="steps pb-2" style={{ paddingLeft: 12, paddingRight: 12 }}>
      <span className="plugin-flags-toggle" role="button" onClick={toggle}>
        <i className={`fas fa-chevron-${open ? 'down' : 'right'} me-1`} />
        Flags
        {!open && <PluginFlagIcons className="ms-2" flags={flags} />}
      </span>
      {open && <PluginFlagsDetails flags={flags} />}
    </div>
  );
}
