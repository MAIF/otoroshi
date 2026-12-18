import React from 'react';
import { Link } from 'react-router-dom';

const DOCS = 'https://www.otoroshi.io/docs';

// the families of events the pages that read elasticsearch need, by projection id
const FAMILIES = {
  'otoroshi.gateway-events': 'gateway events',
  'otoroshi.health-checks': 'health checks',
};

const CARD = {
  flex: '1 1 320px',
  padding: 16,
  borderRadius: 8,
  border: '1px solid var(--border-color)',
  background: 'var(--bg-color_level2)',
};

function DocLink({ path, children }) {
  return (
    <a href={`${DOCS}/${path}`} target="_blank" rel="noopener noreferrer">
      {children} <i className="fas fa-external-link-alt" style={{ fontSize: '0.75em' }} />
    </a>
  );
}

/**
 * What a page that reads elasticsearch shows when there is nothing to show: no elasticsearch to read from, and no
 * active user analytics store keeping the events of `projection`. It says why, and how to set one or the other up.
 */
export function AnalyticsSetupHint({ env, projection }) {
  const family = FAMILIES[projection] || projection;
  const exporterId = env.userAnalytics && env.userAnalyticsExporter;
  return (
    <div className="d-flex justify-content-center mt-4">
      <div style={{ maxWidth: 980, width: '100%' }}>
        <h4>
          <i className="fas fa-chart-line me-2" />
          Nothing to show yet
        </h4>
        {exporterId ? (
          <p className="mt-3">
            This page reads its data from Elasticsearch, which is not configured, or from the active
            user analytics store, which leaves the <strong>{family}</strong> out. Store them in the
            user analytics, or set up Elasticsearch.
          </p>
        ) : (
          <p className="mt-3">
            This page reads its data from Elasticsearch, which is not configured, or from a user
            analytics store, and none is active. Set up one or the other to see the{' '}
            <strong>{family}</strong> here.
          </p>
        )}
        <div className="d-flex flex-wrap gap-3 mt-3">
          <div style={CARD}>
            <h5>
              <i className="fas fa-database me-2" />
              User analytics (PostgreSQL)
            </h5>
            {exporterId ? (
              <ol className="mt-2">
                <li>
                  open the{' '}
                  <Link to={`/exporters/edit/${exporterId}`}>active user analytics exporter</Link>;
                </li>
                <li>
                  tick <strong>{family}</strong> in its <em>Captured events</em> and save it.
                </li>
              </ol>
            ) : (
              <ol className="mt-2">
                <li>
                  create a{' '}
                  <Link to="/exporters/add?type=user-analytics&name=User+analytics">
                    user analytics exporter
                  </Link>{' '}
                  writing to a PostgreSQL database;
                </li>
                <li>
                  mark it as the <strong>active</strong> store;
                </li>
                <li>
                  keep the <strong>{family}</strong> in its <em>Captured events</em>.
                </li>
              </ol>
            )}
            <p className="mb-2">
              This page then opens the user analytics dashboard that shows the same thing.
            </p>
            <div className="d-flex flex-wrap gap-2">
              {exporterId ? (
                <Link className="btn btn-sm btn-primary" to={`/exporters/edit/${exporterId}`}>
                  Open the exporter
                </Link>
              ) : (
                <Link
                  className="btn btn-sm btn-primary"
                  to="/exporters/add?type=user-analytics&name=User+analytics"
                >
                  Create a user analytics exporter
                </Link>
              )}
            </div>
            <ul className="mt-3 mb-0" style={{ paddingLeft: 18 }}>
              <li>
                <DocLink path="topics/user-analytics">User analytics</DocLink>
              </li>
              <li>
                <DocLink path="topics/user-analytics#without-elasticsearch">
                  The pages that open user analytics dashboards
                </DocLink>
              </li>
            </ul>
          </div>
          <div style={CARD}>
            <h5>
              <i className="fas fa-search me-2" />
              Elasticsearch
            </h5>
            <ol className="mt-2">
              <li>an Elasticsearch reachable from Otoroshi;</li>
              <li>
                an{' '}
                <Link to="/exporters/add?type=elastic&name=Elasticsearch">
                  Elasticsearch exporter
                </Link>{' '}
                pushing the events of Otoroshi into it;
              </li>
              <li>
                the <Link to="/dangerzone?section=Elastic">Danger Zone</Link> configured to read the
                events back from that same Elasticsearch.
              </li>
            </ol>
            <p className="mb-2">The events take a few minutes to be indexed and appear here.</p>
            <div className="d-flex flex-wrap gap-2">
              <Link
                className="btn btn-sm btn-primary"
                to="/exporters/add?type=elastic&name=Elasticsearch"
              >
                Create an Elasticsearch exporter
              </Link>
              <Link className="btn btn-sm btn-secondary" to="/dangerzone?section=Elastic">
                Configure the reads
              </Link>
            </div>
            <ul className="mt-3 mb-0" style={{ paddingLeft: 18 }}>
              <li>
                <DocLink path="topics/events-and-analytics">Events and analytics</DocLink>
              </li>
              <li>
                <DocLink path="tutorials/export-events-to-elastic">
                  Export the events to Elasticsearch
                </DocLink>
              </li>
            </ul>
          </div>
        </div>
      </div>
    </div>
  );
}
