import React, { Component } from 'react';
import { env as fetchEnv } from '../services/BackOfficeServices';
import { dashboards, restoreDefaults } from '../pages/analytics/service';

// the metadata of a user dashboard that says which default dashboard it was made from
const DEFAULT_ID_KEY = 'otoroshi-default-id';

/** when the active user analytics exporter stores the events of the projection `projectionId` */
export const capturedByUserAnalytics = (projectionId) => (env) =>
  !!env.userAnalytics && (env.userAnalyticsCaptured || []).includes(projectionId);

/**
 * without elasticsearch to read from, when the active user analytics exporter stores the events of the projection
 * `projectionId`, the ones the dashboard shows: without them the page that reads elasticsearch stays
 */
export const insteadOfElastic = (projectionId) => (env) =>
  !env.elasticReads && capturedByUserAnalytics(projectionId)(env);

// the dashboards of the traffic and of the events read the gateway events
const insteadOfElasticForGatewayEvents = insteadOfElastic('otoroshi.gateway-events');

/**
 * Stands in front of a page that reads elasticsearch. Without elasticsearch to read from, and with an active user
 * analytics exporter, it sends to the default user analytics dashboard that shows the same thing, with the filters of
 * the entity of the page (`filters`, as the query of the dashboard url: `route`, `apikey`, `group`, `from`, ...). When
 * that default dashboard was deleted, it says so and lets a super admin create it again. Otherwise it shows the page.
 *
 * It sends there only when the active exporter stores the gateway events the dashboard shows. `when(env)` replaces that
 * condition (the health dashboard needs the health checks, the audit log and the alert log their events, with or
 * without elasticsearch), and `reason` the reason the error page gives.
 */
export class UserAnalyticsInsteadOfElastic extends Component {
  state = { status: 'checking', superAdmin: false, error: null };

  componentDidMount() {
    this.check();
  }

  check = () => {
    fetchEnv()
      .then((env) => {
        const redirect = (this.props.when || insteadOfElasticForGatewayEvents)(env);
        if (!redirect) {
          this.setState({ status: 'page' });
        } else {
          return this.findDashboard().then((dashboard) => {
            if (dashboard) {
              this.goTo(dashboard);
            } else {
              this.setState({ status: 'missing', superAdmin: !!env.superAdmin });
            }
          });
        }
      })
      .catch(() => this.setState({ status: 'page' }));
  };

  findDashboard = () =>
    dashboards
      .findAll()
      .then((all) =>
        (Array.isArray(all) ? all : []).find(
          (d) => (d.metadata || {})[DEFAULT_ID_KEY] === this.props.defaultId
        )
      );

  goTo = (dashboard) => {
    const params = new URLSearchParams();
    Object.entries(this.props.filters || {}).forEach(([key, value]) => {
      if (value != null && value !== '') params.set(key, value);
    });
    const query = params.toString();
    this.props.history.replace(`/user-dashboards/show/${dashboard.id}${query ? `?${query}` : ''}`);
  };

  recreate = () => {
    this.setState({ status: 'checking', error: null });
    restoreDefaults(this.props.defaultId)
      .then((res) => {
        if (res && res.error) {
          this.setState({ status: 'missing', error: res.error });
        } else {
          this.check();
        }
      })
      .catch((e) => this.setState({ status: 'missing', error: e.message }));
  };

  render() {
    const { status, superAdmin, error } = this.state;
    if (status === 'page') {
      return this.props.children;
    }
    if (status !== 'missing') {
      return null;
    }
    return (
      <div className="d-flex justify-content-center mt-5">
        <div
          className="p-4"
          style={{
            maxWidth: 640,
            borderRadius: 8,
            border: '1px solid var(--border-color)',
            background: 'var(--bg-color_level2)',
          }}
        >
          <h4>
            <i className="fas fa-chart-line me-2" />
            The analytics dashboard of this page was deleted
          </h4>
          <p className="mt-3">
            {this.props.reason || 'There is no elasticsearch to read the analytics from'}, so this
            page shows the <code>{this.props.defaultId}</code> user analytics dashboard instead. That
            default dashboard does not exist anymore.
          </p>
          {superAdmin ? (
            <p>Create it again to see the analytics of this page.</p>
          ) : (
            <p>Ask a super admin to create it again from the user analytics dashboards.</p>
          )}
          {error && <div className="alert alert-danger">{error}</div>}
          <div className="d-flex gap-2 mt-3">
            {superAdmin && (
              <button type="button" className="btn btn-primary" onClick={this.recreate}>
                <i className="fas fa-redo me-1" />
                Create the dashboard again
              </button>
            )}
            <button
              type="button"
              className="btn btn-secondary"
              onClick={() => this.props.history.push('/user-dashboards')}
            >
              All the dashboards
            </button>
          </div>
        </div>
      </div>
    );
  }
}

/**
 * The page `Page`, behind a [[UserAnalyticsInsteadOfElastic]] sending to the default dashboard `defaultId` with the
 * filters `filtersOf(props)`, `when` and `reason` of `options` when given
 */
export function withUserAnalyticsInsteadOfElastic(
  Page,
  defaultId,
  filtersOf = () => ({}),
  options = {}
) {
  return function PageOrUserAnalytics(props) {
    return (
      <UserAnalyticsInsteadOfElastic
        history={props.history}
        defaultId={defaultId}
        filters={filtersOf(props)}
        when={options.when}
        reason={options.reason}
      >
        <Page {...props} />
      </UserAnalyticsInsteadOfElastic>
    );
  };
}
