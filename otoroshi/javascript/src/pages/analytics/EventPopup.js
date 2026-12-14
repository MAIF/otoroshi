import React, { useState } from 'react';
import { MonacoInput } from '../../components/inputs';
import { unsecuredCopyToClipboard } from '../../util';

// the clipboard api only exists on secure contexts: the backoffice of a dev instance is often served over http
function copyToClipboard(text) {
  if (navigator.clipboard && window.isSecureContext) {
    return navigator.clipboard.writeText(text);
  }
  unsecuredCopyToClipboard(text);
  return Promise.resolve();
}

function EventContent({ json }) {
  const [copied, setCopied] = useState(false);
  return (
    <div>
      <div className="d-flex justify-content-end mb-2">
        <button
          type="button"
          className="btn btn-sm btn-primary"
          onClick={() =>
            copyToClipboard(json).then(() => {
              setCopied(true);
              setTimeout(() => setCopied(false), 2000);
            })
          }
        >
          <i className={`fas fa-${copied ? 'check' : 'copy'} me-1`} />
          {copied ? 'Copied' : 'Copy'}
        </button>
      </div>
      <MonacoInput
        editorOnly
        language="json"
        height="65vh"
        value={json}
        onChange={() => {}}
        monaco_options={{ readOnly: true }}
      />
    </div>
  );
}

/** shows a stored event whole, in a wide popup, read only, with a button that copies it */
export function showEvent(event, title = 'Event') {
  return window.newAlert(<EventContent json={JSON.stringify(event, null, 2)} />, title, null, {
    width: '80vw',
    maxWidth: '80vw',
  });
}
