import React, { Component } from 'react';
import { BrowserRouter as Router, Route, Link, Switch, withRouter } from 'react-router-dom';
import queryString from 'query-string';

//[REMOVE SERVICEDESC] import { ServicePage } from '../pages/ServicePage';
//[REMOVE SERVICEDESC] import { ServiceAnalyticsPage } from '../pages/ServiceAnalyticsPage';
import { UserDashboardsPage } from '../pages/analytics/UserDashboardsPage';
import { UserDashboardViewPage } from '../pages/analytics/UserDashboardViewPage';
import { UserAlertsPage } from '../pages/analytics/UserAlertsPage';
import { UserAlertEventsPage } from '../pages/analytics/UserAlertEventsPage';
//[REMOVE SERVICEDESC] import { DocumentationPage } from '../pages/DocumentationPage';
//[REMOVE SERVICEDESC] import { ServiceApiKeysPage, ApiKeysPage } from '../pages/ServiceApiKeysPage';
import { ApiKeysPage } from '../pages/ServiceApiKeysPage';
import { GlobalNodeEventStreamPage } from '../pages/GlobalNodeEventStreamPage';
//[REMOVE SERVICEDESC] import { ServiceHealthPage } from '../pages/ServiceHealthPage';
//[REMOVE SERVICEDESC] import { ServiceEventsPage } from '../pages/ServiceEventsPage';
//[REMOVE SERVICEDESC] import { ServiceLiveStatsPage } from '../pages/ServiceLiveStatsPage';
import { NotFoundPage } from '../pages/NotFoundPage';
import { DangerZonePage } from '../pages/DangerZonePage';
import { DataExportersPage } from '../pages/DataExportersPage';
import { GroupsPage } from '../pages/GroupsPage';
import { HomePage } from '../pages/HomePage';
//[REMOVE SERVICEDESC] import { ServicesPage } from '../pages/ServicesPage';
import { SessionsPage } from '../pages/SessionsPage';
import { DraftsPage } from '../pages/DraftsPage';
import { U2FRegisterPage } from '../pages/U2FRegisterPage';
//[REMOVE SERVICEDESC] import { CleverPage } from '../pages/CleverPage';
import { EurekaServersPage } from '../pages/EurekaServersPage';
import { EurekaServerPage } from '../pages/EurekaServerPage';
import { AuditPage } from '../pages/AuditPage';
import { LoggersPage } from '../pages/LoggersPage';
import { AlertPage } from '../pages/AlertPage';
import { PrivateAppsSessionsPage } from '../pages/PrivateAppsSessionsPage';
import { GlobalEventsPage } from '../pages/GlobalEventsPage';
import { GlobalAnalyticsPage } from '../pages/GlobalAnalyticsPage';
import { GlobalStatusPage } from '../pages/GlobalStatusPage';
import { SnowMonkeyPage } from '../pages/SnowMonkeyPage';
import { JwtVerifiersPage } from '../pages/JwtVerifiersPage';
import { AuthModuleConfigsPage } from '../pages/AuthModuleConfigsPage';
import { CertificatesPage } from '../pages/CertificatesPage';
import { ClusterPage } from '../pages/ClusterPage';
import { TunnelsPage, TunnelPage } from '../pages/TunnelsPage';
import { ScriptsPage } from '../pages/ScriptsPage';
import { WasmPluginsPage } from '../pages/WasmPluginsPage';
import { ClientValidatorsPage } from '../pages/ClientValidatorsPage';
import { GroupStatsPage } from '../pages/GroupStatsPage';
import { ApiKeyStatsPage } from '../pages/ApiKeyStatsPage';
import { TcpServicesPage } from '../pages/TcpServicesPage';
import { ProvidersDashboardPage } from '../pages/ProvidersDashboardPage';
import { ResourceLoaderPage } from '../pages/ResourceLoaderPage';
import TesterPage from '../pages/TesterPage';
import RouteDesignerPage from '../pages/RouteDesigner';
import ApiEditorPage from '../pages/ApiEditor';
import { BackendsPage } from '../pages/BackendsPage';
import { MetricsPage } from '../pages/MetricsPage';
import { AtomicDesignPage } from '../pages/AtomicDesignPage';
import { FeaturesPage } from '../pages/FeaturesPage';
import { ErrorTemplatesPage } from '../pages/ErrorTemplatePage';

import { TopBar } from '../components/TopBar';
import { ReloadNewVersion } from '../components/ReloadNewVersion';
import { UpdateOtoroshiVersion } from '../components/UpdateOtoroshiVersion';
import { DefaultSidebar } from '../components/DefaultSidebar';
import { DynamicSidebar } from '../components/DynamicSidebar';
import SidebarModeToggle from '../components/SidebarModeToggle';
// import { DynamicTitle } from '../components/DynamicTitle';
import { dynamicTitleContent, DynamicTitleSignal } from '../components/DynamicTitleSignal';

import * as BackOfficeServices from '../services/BackOfficeServices';

import { createTooltip } from '../tooltips';
import { TenantsPage } from '../pages/TenantsPage';
import { TeamsPage } from '../pages/TeamsPage';
import { UserRightsPoliciesPage } from '../pages/UserRightsPoliciesPage';
import { PersonalAdminApikeyPage } from '../pages/PersonalAdminApikeyPage';
import { Toasts } from '../components/Toasts';
import { NgFormPlayground } from '../components/nginputs';
import { NgSelectRenderer } from '../components/nginputs';
import Loader from '../components/Loader';
import { RouteTemplatesPage } from '../pages/RouteTemplatesPage';
import {
  withUserAnalyticsInsteadOfElastic,
  capturedByUserAnalytics,
} from '../components/UserAnalyticsInsteadOfElastic';

//[REMOVE SERVICEDESC] class ServiceDescriptorsMigrationPopup extends Component {
//[REMOVE SERVICEDESC] render() {
//[REMOVE SERVICEDESC] return (
//[REMOVE SERVICEDESC] <>
//[REMOVE SERVICEDESC] <div className="modal-body">
//[REMOVE SERVICEDESC] <p style={{ textAlign: 'justify' }}>
//[REMOVE SERVICEDESC] It seems that you are still using Service Descriptors to route traffic, as you may know,
//[REMOVE SERVICEDESC] Service Descriptors have been deprecated for{' '}
//[REMOVE SERVICEDESC] <span style={{ fontWeight: 'bold', color: 'var(--color-red)' }}>the last 4 years</span>,
//[REMOVE SERVICEDESC] since the rewrite of the proxy engine.
//[REMOVE SERVICEDESC] </p>
//[REMOVE SERVICEDESC] <p style={{ textAlign: 'justify' }}>
//[REMOVE SERVICEDESC] The next major version of Otoroshi (
//[REMOVE SERVICEDESC] <span style={{ fontWeight: 'bold', color: 'var(--color-red)' }}>v18.0.0</span>) will{' '}
//[REMOVE SERVICEDESC] <span style={{ fontWeight: 'bold', color: 'var(--color-red)' }}>remove support</span>{' '}
//[REMOVE SERVICEDESC] for Service Descriptors (probably in 2026). Once this version will be deployed, all your
//[REMOVE SERVICEDESC] remaning Service Descriptors will be automatically migrated and deleted without further
//[REMOVE SERVICEDESC] notice.
//[REMOVE SERVICEDESC] </p>
//[REMOVE SERVICEDESC] <p style={{ textAlign: 'justify' }}>
//[REMOVE SERVICEDESC] We count{' '}
//[REMOVE SERVICEDESC] <a href="/bo/dashboard/services" target="_blank">
//[REMOVE SERVICEDESC] <span style={{ fontWeight: 'bold', color: 'var(--color-red)' }}>
//[REMOVE SERVICEDESC] {this.props.count}
//[REMOVE SERVICEDESC] </span>{' '}
//[REMOVE SERVICEDESC] Service Descriptor
//[REMOVE SERVICEDESC] </a>{' '}
//[REMOVE SERVICEDESC] remaining in your database. For more information about that, please read{' '}
//[REMOVE SERVICEDESC] <a href="https://www.otoroshi.io/docs/topics/deprecating-sd" target="_blank">
//[REMOVE SERVICEDESC] the documentation
//[REMOVE SERVICEDESC] </a>
//[REMOVE SERVICEDESC] </p>
//[REMOVE SERVICEDESC] <p style={{ textAlign: 'justify' }}>Thanks for your understanding.</p>
//[REMOVE SERVICEDESC] </div>
//[REMOVE SERVICEDESC] <div className="modal-footer">
//[REMOVE SERVICEDESC] <button type="button" className="btn btn-danger" onClick={(e) => this.props.ok()}>
//[REMOVE SERVICEDESC] Close
//[REMOVE SERVICEDESC] </button>
//[REMOVE SERVICEDESC] </div>
//[REMOVE SERVICEDESC] </>
//[REMOVE SERVICEDESC] );
//[REMOVE SERVICEDESC] }
//[REMOVE SERVICEDESC] }

class AnonymousReportingEnabled extends Component {
  render() {
    return (
      <>
        <div className="modal-body">
          <p style={{ textAlign: 'justify' }}>
            As you may know, Otoroshi is an open-source project. As such, we don't have much
            feedback from our users. But this feedback is essential for us to shape the future of
            Otoroshi.
          </p>
          <p style={{ textAlign: 'justify' }}>
            The best way to help is to enable{' '}
            <span style={{ fontWeight: 'bold' }}>anonymous reporting</span>. This feature allow
            Otoroshi to send us periodical reports.
          </p>
          <p style={{ textAlign: 'justify' }}>
            It won't send sensitive or personnal data, just a bunch of statistics about your usage
            of otoroshi (see{' '}
            <a href="https://www.otoroshi.io/docs/topics/anonymous-reporting">the documentation</a>
            ).
          </p>
          <p style={{ textAlign: 'justify' }}>
            At any moment, you can turn off anonymous reporting from the danger zone.
          </p>
          <p style={{ textAlign: 'justify' }}>Thanks for helping us building better products !</p>
        </div>
        <div className="modal-footer">
          <button type="button" className="btn btn-danger" onClick={this.props.cancel}>
            No, thanks
          </button>
          <button type="button" className="btn btn-success" onClick={(e) => this.props.ok(true)}>
            Enable anonymous reporting
          </button>
        </div>
      </>
    );
  }
}

class AnonymousReportingEnable extends Component {
  render() {
    return (
      <>
        <div className="modal-body">enable it in config file !</div>
        <div className="modal-footer">
          <button type="button" className="btn btn-danger" onClick={this.props.cancel}>
            Cancel
          </button>
          <button type="button" className="btn btn-success" onClick={(e) => this.props.ok(true)}>
            Enable anonymous reporting
          </button>
        </div>
      </>
    );
  }
}

// the pages that read elasticsearch, or the user analytics dashboards that show the same without elasticsearch
const GlobalAnalyticsPageOrUserAnalytics = withUserAnalyticsInsteadOfElastic(
  GlobalAnalyticsPage,
  'analytics-default-overview',
  () => ({ from: 'now-24h' }),
  { title: 'Analytics' }
);
const GlobalEventsPageOrUserAnalytics = withUserAnalyticsInsteadOfElastic(
  GlobalEventsPage,
  'analytics-default-events',
  () => ({ from: 'now-1h' }),
  { title: 'Events log' }
);
const GroupStatsPageOrUserAnalytics = withUserAnalyticsInsteadOfElastic(
  GroupStatsPage,
  'analytics-default-group',
  (props) => ({ group: props.params.titem, from: 'now-24h' }),
  { title: 'Group analytics' }
);
const GlobalStatusPageOrUserAnalytics = withUserAnalyticsInsteadOfElastic(
  GlobalStatusPage,
  'analytics-default-health',
  () => ({ from: 'now-30d' }),
  { projection: 'otoroshi.health-checks', title: 'Global status' }
);
// the audit log and the alert log read the datastore: they send to their dashboards when the active user analytics
// exporter stores the audit events and the alerts
const AuditPageOrUserAnalytics = withUserAnalyticsInsteadOfElastic(
  AuditPage,
  'analytics-default-audit',
  () => ({ from: 'now-7d' }),
  {
    when: capturedByUserAnalytics('otoroshi.audit-events'),
    reason: 'The user analytics store the audit events',
  }
);
const AlertPageOrUserAnalytics = withUserAnalyticsInsteadOfElastic(
  AlertPage,
  'analytics-default-alerts',
  () => ({ from: 'now-7d' }),
  {
    when: capturedByUserAnalytics('otoroshi.alerts'),
    reason: 'The user analytics store the alerts',
  }
);
const ApiKeyStatsPageOrUserAnalytics = withUserAnalyticsInsteadOfElastic(
  ApiKeyStatsPage,
  'analytics-default-apikey',
  (props) => ({ apikey: props.params.titem, from: 'now-24h' }),
  { title: 'ApiKey analytics' }
);

const SIDEBAR_MODE_KEY = 'otoroshi-sidebar-mode';

// Reads the persisted sidebar mode, migrating from the legacy boolean flag if needed
function readSidebarMode() {
  const stored = window.localStorage.getItem(SIDEBAR_MODE_KEY);
  if (stored === 'expanded' || stored === 'collapsed' || stored === 'hover') {
    return stored;
  }
  const legacy = window.localStorage.getItem('otoroshi-sidebar-open');
  return legacy === 'false' ? 'collapsed' : 'expanded';
}

const sidebarModeOnLoad = readSidebarMode();
const sidebarOpenOnLoad = sidebarModeOnLoad === 'expanded';

export const SidebarContext = React.createContext({
  sidebarOpen: sidebarOpenOnLoad,
  shortcuts: [],
});

class BackOfficeAppContainer extends Component {
  constructor(props) {
    super(props);
    this.state = {
      shortMenu: true,
      groups: [],
      lines: [],
      catchedError: null,
      env: null,
      loading: true,
      sidebarMode: sidebarModeOnLoad,
      sidebarHovered: false,
    };
  }

  // Effective open/closed state derived from the selected sidebar mode
  isSidebarOpened = () => {
    const { sidebarMode, sidebarHovered } = this.state;
    return sidebarMode === 'expanded' || (sidebarMode === 'hover' && sidebarHovered);
  };

  setSidebarMode = (sidebarMode) => {
    window.localStorage.setItem(SIDEBAR_MODE_KEY, sidebarMode);
    window.localStorage.setItem('otoroshi-sidebar-open', String(sidebarMode === 'expanded'));
    this.setState({ sidebarMode, sidebarHovered: false });
  };

  //[REMOVE SERVICEDESC] addService = (e) => {
  //[REMOVE SERVICEDESC] if (e && e.preventDefault) e.preventDefault();
  //[REMOVE SERVICEDESC] BackOfficeServices.createNewService().then((r) => {
  //[REMOVE SERVICEDESC] ServicePage.__willCreateService = r;
  //[REMOVE SERVICEDESC] this.props.history.push({
  //[REMOVE SERVICEDESC] pathname: `/lines/${r.env}/services/${r.id}`,
  //[REMOVE SERVICEDESC] });
  //[REMOVE SERVICEDESC] });
  //[REMOVE SERVICEDESC] };

  componentWillReceiveProps(nextProps) {
    if (nextProps.children !== this.props.children) {
      DynamicSidebar.setContent(null);
    }
  }

  triggerAnonymousReportingPopup = (env) => {
    if (env.anonymousReporting.should_ask) {
      if (!env.anonymousReporting.should_enable) {
        window
          .popup(
            'Enable anonymous reporting',
            (ok, cancel) => <AnonymousReportingEnabled ok={ok} cancel={cancel} />,
            { style: { width: '100%' } }
          )
          .then((enable) => {
            if (enable) {
              BackOfficeServices.anonymousReporting({ enabled: true });
            } else {
              BackOfficeServices.anonymousReporting({ enabled: false });
            }
          });
      } else {
        // Do something here as the user disabled it on purpose in static config ???
      }
    }
  };

  //[REMOVE SERVICEDESC] triggerServiceDescriptorsMigrationPopup = (env) => {
  //[REMOVE SERVICEDESC] if (env.serviceDescriptorsCount > 0) {
  //[REMOVE SERVICEDESC] const key = 'otoroshi-migrate-service-descs-popup';
  //[REMOVE SERVICEDESC] const last = JSON.parse(localStorage.getItem(key) || '{"last_seen":0}').last_seen || 0;
  //[REMOVE SERVICEDESC] const ttl = last + 8 * 24 * 60 * 60 * 1000;
  //[REMOVE SERVICEDESC] if (ttl < Date.now()) {
  //[REMOVE SERVICEDESC] window
  //[REMOVE SERVICEDESC] .popup(
  //[REMOVE SERVICEDESC] 'Service Descriptors Sunsetting',
  //[REMOVE SERVICEDESC] (ok, cancel) => (
  //[REMOVE SERVICEDESC] <ServiceDescriptorsMigrationPopup
  //[REMOVE SERVICEDESC] count={env.serviceDescriptorsCount}
  //[REMOVE SERVICEDESC] ok={ok}
  //[REMOVE SERVICEDESC] cancel={cancel}
  //[REMOVE SERVICEDESC] />
  //[REMOVE SERVICEDESC] ),
  //[REMOVE SERVICEDESC] { style: { width: '100%' } }
  //[REMOVE SERVICEDESC] )
  //[REMOVE SERVICEDESC] .then(() => {
  //[REMOVE SERVICEDESC] localStorage.setItem(key, JSON.stringify({ last_seen: Date.now() }));
  //[REMOVE SERVICEDESC] });
  //[REMOVE SERVICEDESC] }
  //[REMOVE SERVICEDESC] }
  //[REMOVE SERVICEDESC] };

  componentDidMount() {
    Promise.all([
      BackOfficeServices.env(),
      BackOfficeServices.fetchLines(),
      BackOfficeServices.findAllGroups(),
    ]).then(([env, lines, groups]) => {
      this.setState({
        env,
        lines,
        groups,
        loading: false,
        usedNewEngine: env.newEngineEnabled,
      });
      this.triggerAnonymousReportingPopup(env);
      //[REMOVE SERVICEDESC] this.triggerServiceDescriptorsMigrationPopup(env);
    });
    this.readShortMenu();
  }

  componentDidCatch(e) {
    this.setState({ catchedError: e });
  }

  decorate = (Component, props) => {
    const newProps = { ...props };
    const query = queryString.parse((props.location || { search: '' }).search) || {};
    newProps.location.query = query;
    newProps.params = newProps.match.params || {};
    return (
      <Component
        globalEnv={this.state.env}
        // Pass env to the child to avoid to fetch it again
        env={this.state.env}
        reloadEnv={this.reloadEnv}
        setTitle={(t) => (dynamicTitleContent.value = t)}
        getTitle={() => dynamicTitleContent.value}
        setSidebarContent={(c) => DynamicSidebar.setContent(c)}
        openedSidebar={this.isSidebarOpened()}
        {...newProps}
      />
    );
  };

  readShortMenu = () => {
    const shortMenuStr = window.localStorage.getItem('otoroshi-short-menu') || 'true';
    const shortMenu = shortMenuStr === 'true';
    this.setState({ shortMenu });
  };

  toggleShortMenu = () => {
    const newShortMenu = !this.state.shortMenu;
    window.localStorage.setItem('otoroshi-short-menu', String(newShortMenu));
    this.setState({ shortMenu: newShortMenu });
  };

  reloadEnv = () => {
    BackOfficeServices.env().then((env) => this.setState({ env }));
  };

  render() {
    const isEdition =
      window.location.pathname.includes('/edit') || window.location.pathname.includes('/add');
    const classes = ['page-container', isEdition ? 'page-container--centered' : ''];
    if (
      this.props.children &&
      this.props.children.type &&
      this.props.children.type.backOfficeClassName
    ) {
      classes.push(this.props.children.type.backOfficeClassName);
    }

    let shortcuts = [];
    if (
      this.state.env &&
      this.state.env.user_preferences &&
      this.state.env.user_preferences.preferences
    ) {
      shortcuts = this.state.env.user_preferences.preferences.backoffice_sidebar_shortcuts || [];
    }

    const { sidebarMode } = this.state;
    const openedSidebar = this.isSidebarOpened();
    const hoverMode = sidebarMode === 'hover';
    const showSidebarToggle = !window.location.pathname.includes('/designer');

    return (
      <Loader loading={this.state.loading}>
        <SidebarContext.Provider
          value={{
            shortcuts,
            reloadEnv: this.reloadEnv,
            openedSidebar,
            toggleSibebar: (opened) => this.setSidebarMode(opened ? 'expanded' : 'collapsed'),
            width: () => (openedSidebar ? 250 : 52),
          }}
        >
          <ReloadNewVersion />
          {this.state.env && (
            <>
              <UpdateOtoroshiVersion env={this.state.env} />
              <TopBar
                reloadEnv={this.reloadEnv}
                shortMenu={this.state.shortMenu}
                setSidebarContent={(c) => DynamicSidebar.setContent(c)}
                setTitle={(t) => (dynamicTitleContent.value = t)}
                getTitle={() => dynamicTitleContent.value}
                {...this.props}
                changePassword={this.state.env.changePassword}
                env={this.state.env}
              />
            </>
          )}
          <div
            id="otoroshi-container"
            className={sidebarMode === 'expanded' ? 'sidebar--expanded' : ''}
            style={{ height: 'calc(100vh - 52px)' /*, overflow: 'hidden'*/ }}
          >
            <div className="d-flex" style={{ position: 'relative' }}>
              {hoverMode && <div className="sidebar-spacer" />}
              <div
                className={`sidebar ${!openedSidebar ? 'sidebar--closed' : ''} ${
                  hoverMode ? 'sidebar--hover' : ''
                }`}
                id="sidebar"
                onMouseEnter={hoverMode ? () => this.setState({ sidebarHovered: true }) : undefined}
                onMouseLeave={
                  hoverMode ? () => this.setState({ sidebarHovered: false }) : undefined
                }
              >
                <div className={`sidebar-content ${openedSidebar ? 'ps-2' : 'px-1'}`}>
                  {this.state.env && (
                    <GlobalTenantSelector
                      env={this.state.env}
                      openedSidebar={openedSidebar}
                      toggleSidebar={() => this.setSidebarMode('expanded')}
                    />
                  )}
                  <DynamicSidebar />
                  <DefaultSidebar
                    lines={this.state.lines}
                    addService={this.addService}
                    env={this.state.env}
                  />
                  <div className="bottom-sidebar">
                    {this.state.env && (
                      <span onClick={(e) => (window.location = '/bo/dashboard/snowmonkey')}>
                        {this.state.env.snowMonkeyRunning &&
                          window.location.pathname !== '/bo/dashboard/snowmonkey' && (
                            <div className="screen">
                              <p>Snow monkey is running...</p>
                            </div>
                          )}
                      </span>
                    )}
                  </div>
                </div>
                {showSidebarToggle && (
                  <SidebarModeToggle
                    mode={sidebarMode}
                    opened={openedSidebar}
                    onChange={this.setSidebarMode}
                  />
                )}
              </div>
              <div
                className="flex-fill px-3"
                style={{ overflowX: 'auto' }}
                id="content-scroll-container-parent"
              >
                <div className={classes.join(' ')} id="content-scroll-container">
                  <DynamicTitleSignal env={this.state.env} reloadEnv={this.reloadEnv} />
                  {!this.state.catchedError && (
                    <Switch>
                      <Route
                        exact
                        path="/"
                        component={(props) =>
                          this.decorate(HomePage, {
                            ...props,
                            env: this.state.env,
                            usedNewEngine: this.state.usedNewEngine,
                          })
                        }
                      />
                      {Otoroshi.extensions()
                        .flatMap((ext) => ext.routes || [])
                        .map((item) => {
                          return (
                            <Route
                              key={item.path}
                              path={item.path}
                              component={(props) => this.decorate(item.component, props)}
                            />
                          );
                        })}
                      {/*[REMOVE SERVICEDESC]
                      <Route
                        path="/lines/:lineId/services/:serviceId/stats"
                        component={(props) => this.decorate(ServiceLiveStatsPage, props)}
                      />
                      <Route
                        path="/lines/:lineId/services/:serviceId/events"
                        component={(props) => this.decorate(ServiceEventsPage, props)}
                      />
                      <Route
                        path="/lines/:lineId/services/:serviceId/analytics"
                        component={(props) => this.decorate(ServiceAnalyticsPage, props)}
                      />
                      <Route
                        path="/lines/:lineId/services/:serviceId/health"
                        component={(props) => this.decorate(ServiceHealthPage, props)}
                      />
                      <Route
                        path="/lines/:lineId/services/:serviceId/doc"
                        component={(props) => this.decorate(DocumentationPage, props)}
                      />
                      <Route
                        path="/lines/:lineId/services/:serviceId/apikeys/:taction/:titem/stats"
                        component={(props) =>
                          this.decorate(ApiKeyStatsPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      <Route
                        path="/lines/:lineId/services/:serviceId/apikeys/:taction/:titem"
                        component={(props) =>
                          this.decorate(ServiceApiKeysPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      <Route
                        path="/lines/:lineId/services/:serviceId/apikeys/:taction"
                        component={(props) =>
                          this.decorate(ServiceApiKeysPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      <Route
                        path="/lines/:lineId/services/:serviceId/apikeys"
                        component={(props) =>
                          this.decorate(ServiceApiKeysPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      */}
                      <Route
                        path={['/routes/:routeId', '/routes']}
                        component={(props) => (
                          <RouteDesignerPage
                            globalEnv={this.state.env}
                            reloadEnv={this.reloadEnv}
                            setTitle={(t) => (dynamicTitleContent.value = t)}
                            getTitle={() => dynamicTitleContent.value}
                            setSidebarContent={(c) => DynamicSidebar.setContent(c)}
                            openedSidebar={openedSidebar}
                            {...props}
                          />
                        )}
                      />
                      <Route
                        path={['/apis/:apiId', '/apis']}
                        component={(props) => (
                          <ApiEditorPage
                            globalEnv={this.state.env}
                            reloadEnv={this.reloadEnv}
                            setTitle={(t) => (dynamicTitleContent.value = t)}
                            getTitle={() => dynamicTitleContent.value}
                            setSidebarContent={(c) => DynamicSidebar.setContent(c)}
                            openedSidebar={openedSidebar}
                            {...props}
                          />
                        )}
                      />
                      <Route
                        path="/ngforms"
                        component={(props) => (
                          <NgFormPlayground
                            globalEnv={this.state.env}
                            setTitle={(t) => (dynamicTitleContent.value = t)}
                            getTitle={() => dynamicTitleContent.value}
                            {...props}
                          />
                        )}
                      />
                      <Route
                        path="/metrics"
                        component={(props) => (
                          <MetricsPage
                            globalEnv={this.state.env}
                            setTitle={(t) => (dynamicTitleContent.value = t)}
                            getTitle={() => dynamicTitleContent.value}
                            {...props}
                          />
                        )}
                      />
                      <Route
                        path="/apikeys/:taction/:titem/stats"
                        component={(props) => this.decorate(ApiKeyStatsPageOrUserAnalytics, props)}
                      />
                      <Route
                        path="/apikeys/:taction/:titem"
                        component={(props) =>
                          this.decorate(ApiKeysPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      <Route
                        path="/apikeys/:taction"
                        component={(props) =>
                          this.decorate(ApiKeysPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      <Route
                        path="/apikeys"
                        component={(props) =>
                          this.decorate(ApiKeysPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      <Route
                        path="/backends/:taction/:titem"
                        component={(props) =>
                          this.decorate(BackendsPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      <Route
                        path="/backends/:taction"
                        component={(props) =>
                          this.decorate(BackendsPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      <Route
                        path="/backends"
                        component={(props) =>
                          this.decorate(BackendsPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      <Route
                        path="/organizations/:taction/:titem"
                        component={(props) =>
                          this.decorate(TenantsPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      <Route
                        path="/organizations/:taction"
                        component={(props) =>
                          this.decorate(TenantsPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      <Route
                        path="/organizations"
                        component={(props) =>
                          this.decorate(TenantsPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      <Route
                        path="/teams/:taction/:titem"
                        component={(props) =>
                          this.decorate(TeamsPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      <Route
                        path="/teams/:taction"
                        component={(props) =>
                          this.decorate(TeamsPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      <Route
                        path="/teams"
                        component={(props) =>
                          this.decorate(TeamsPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      <Route
                        path="/user-rights-policies/:taction/:titem"
                        component={(props) =>
                          this.decorate(UserRightsPoliciesPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      <Route
                        path="/user-rights-policies/:taction"
                        component={(props) =>
                          this.decorate(UserRightsPoliciesPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      <Route
                        path="/user-rights-policies"
                        component={(props) =>
                          this.decorate(UserRightsPoliciesPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      <Route
                        path="/my-admin-apikey"
                        component={(props) =>
                          this.decorate(PersonalAdminApikeyPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      <Route
                        path="/error-templates/:taction/:titem"
                        component={(props) =>
                          this.decorate(ErrorTemplatesPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      <Route
                        path="/error-templates/:taction"
                        component={(props) =>
                          this.decorate(ErrorTemplatesPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      <Route
                        path="/error-templates"
                        component={(props) =>
                          this.decorate(ErrorTemplatesPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      <Route
                        path="/route-templates/:taction/:titem"
                        component={(props) =>
                          this.decorate(RouteTemplatesPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      <Route
                        path="/route-templates/:taction"
                        component={(props) =>
                          this.decorate(RouteTemplatesPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      <Route
                        path="/route-templates"
                        component={(props) =>
                          this.decorate(RouteTemplatesPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      {/*[REMOVE SERVICEDESC]
                      <Route
                        path="/lines/:lineId/services/:serviceId"
                        component={(props) =>
                          this.decorate(ServicePage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      <Route
                        path="/services/:taction/:titem"
                        component={(props) => this.decorate(ServicesPage, props)}
                      />
                      <Route
                        path="/services/:taction"
                        component={(props) => this.decorate(ServicesPage, props)}
                      />
                      <Route
                        path="/services"
                        component={(props) => this.decorate(ServicesPage, props)}
                      />
                      */}
                      <Route
                        path="/tcp/services/:taction/:titem"
                        component={(props) => this.decorate(TcpServicesPage, props)}
                      />
                      <Route
                        path="/tcp/services/:taction"
                        component={(props) => this.decorate(TcpServicesPage, props)}
                      />
                      <Route
                        path="/tcp/services"
                        component={(props) => this.decorate(TcpServicesPage, props)}
                      />

                      <Route
                        path="/groups/:taction/:titem/stats"
                        component={(props) => this.decorate(GroupStatsPageOrUserAnalytics, props)}
                      />
                      <Route
                        path="/groups/:taction/:titem"
                        component={(props) => this.decorate(GroupsPage, props)}
                      />
                      <Route
                        path="/groups/:taction"
                        component={(props) => this.decorate(GroupsPage, props)}
                      />
                      <Route
                        path="/groups"
                        component={(props) => this.decorate(GroupsPage, props)}
                      />
                      <Route
                        path="/features"
                        component={(props) =>
                          this.decorate(FeaturesPage, {
                            ...props,
                            shortMenu: this.state.shortMenu,
                            toggleShortMenu: this.toggleShortMenu,
                          })
                        }
                      />

                      <Route
                        path="/certificates/:taction/:titem"
                        component={(props) => this.decorate(CertificatesPage, props)}
                      />
                      <Route
                        path="/certificates/:taction"
                        component={(props) => this.decorate(CertificatesPage, props)}
                      />
                      <Route
                        path="/certificates"
                        component={(props) => this.decorate(CertificatesPage, props)}
                      />

                      <Route
                        path="/cluster"
                        component={(props) => this.decorate(ClusterPage, props)}
                      />
                      <Route
                        path="/tunnels/:id"
                        component={(props) => this.decorate(TunnelPage, props)}
                      />
                      <Route
                        path="/tunnels"
                        component={(props) => this.decorate(TunnelsPage, props)}
                      />

                      <Route
                        path="/exporters/:taction/:titem"
                        component={(props) => this.decorate(DataExportersPage, props)}
                      />
                      <Route
                        path="/exporters/:taction"
                        component={(props) => this.decorate(DataExportersPage, props)}
                      />
                      <Route
                        path="/exporters"
                        component={(props) => this.decorate(DataExportersPage, props)}
                      />
                      <Route
                        path="/dangerzone"
                        component={(props) => this.decorate(DangerZonePage, props)}
                      />
                      <Route
                        path="/sessions/admin"
                        component={(props) => this.decorate(SessionsPage, props)}
                      />
                      <Route
                        path="/sessions/private"
                        component={(props) => this.decorate(PrivateAppsSessionsPage, props)}
                      />
                      {/*[REMOVE SERVICEDESC]
                      <Route
                        path="/clever"
                        component={(props) => this.decorate(CleverPage, props)}
                      />
                      */}
                      <Route
                        path="/eureka-servers/edit/:eurekaServerId"
                        component={(props) => this.decorate(EurekaServerPage, props)}
                      />
                      <Route
                        path="/eureka-servers"
                        component={(props) => this.decorate(EurekaServersPage, props)}
                      />
                      <Route
                        path="/audit"
                        component={(props) => this.decorate(AuditPageOrUserAnalytics, props)}
                      />
                      <Route
                        path="/alerts"
                        component={(props) => this.decorate(AlertPageOrUserAnalytics, props)}
                      />
                      <Route
                        path="/loggers"
                        component={(props) => this.decorate(LoggersPage, props)}
                      />
                      <Route
                        path="/stats"
                        component={(props) =>
                          this.decorate(GlobalAnalyticsPageOrUserAnalytics, props)
                        }
                      />
                      <Route
                        path="/status"
                        component={(props) => this.decorate(GlobalStatusPageOrUserAnalytics, props)}
                      />
                      <Route
                        path="/user-dashboards/show/:titem"
                        component={(props) => this.decorate(UserDashboardViewPage, props)}
                      />
                      <Route
                        path="/user-dashboards/:taction/:titem"
                        component={(props) => this.decorate(UserDashboardsPage, props)}
                      />
                      <Route
                        path="/user-dashboards/:taction"
                        component={(props) => this.decorate(UserDashboardsPage, props)}
                      />
                      <Route
                        path="/user-dashboards"
                        component={(props) => this.decorate(UserDashboardsPage, props)}
                      />
                      <Route
                        path="/user-alert-events/:titem"
                        component={(props) => this.decorate(UserAlertEventsPage, props)}
                      />
                      <Route
                        path="/user-alerts/:taction/:titem"
                        component={(props) => this.decorate(UserAlertsPage, props)}
                      />
                      <Route
                        path="/user-alerts/:taction"
                        component={(props) => this.decorate(UserAlertsPage, props)}
                      />
                      <Route
                        path="/user-alerts"
                        component={(props) => this.decorate(UserAlertsPage, props)}
                      />
                      <Route
                        path="/events"
                        component={(props) => this.decorate(GlobalEventsPageOrUserAnalytics, props)}
                      />
                      <Route
                        path="/node/eventstream"
                        component={(props) => this.decorate(GlobalNodeEventStreamPage, props)}
                      />
                      <Route
                        path="/snowmonkey"
                        component={(props) => this.decorate(SnowMonkeyPage, props)}
                      />
                      <Route
                        path="/jwt-verifiers/:taction/:titem"
                        component={(props) => this.decorate(JwtVerifiersPage, props)}
                      />
                      <Route
                        path="/jwt-verifiers/:taction"
                        component={(props) => this.decorate(JwtVerifiersPage, props)}
                      />
                      <Route
                        path="/jwt-verifiers"
                        component={(props) => this.decorate(JwtVerifiersPage, props)}
                      />
                      <Route
                        path="/resources-loader"
                        component={(props) => this.decorate(ResourceLoaderPage, props)}
                      />
                      <Route
                        path="/tester"
                        component={(props) => this.decorate(TesterPage, props)}
                      />
                      <Route
                        path="/validation-authorities/:taction/:titem"
                        component={(props) => this.decorate(ClientValidatorsPage, props)}
                      />
                      <Route
                        path="/validation-authorities/:taction"
                        component={(props) => this.decorate(ClientValidatorsPage, props)}
                      />
                      <Route
                        path="/validation-authorities"
                        component={(props) => this.decorate(ClientValidatorsPage, props)}
                      />
                      <Route
                        path="/auth-configs/:taction/:titem"
                        component={(props) => this.decorate(AuthModuleConfigsPage, props)}
                      />
                      <Route
                        path="/auth-configs/:taction"
                        component={(props) => this.decorate(AuthModuleConfigsPage, props)}
                      />
                      <Route
                        path="/auth-configs"
                        component={(props) => this.decorate(AuthModuleConfigsPage, props)}
                      />
                      <Route
                        path="/plugins/:taction/:titem"
                        component={(props) => this.decorate(ScriptsPage, props)}
                      />
                      <Route
                        path="/plugins/:taction"
                        component={(props) => this.decorate(ScriptsPage, props)}
                      />
                      <Route
                        path="/plugins"
                        component={(props) => this.decorate(ScriptsPage, props)}
                      />
                      <Route
                        path="/wasm-plugins/:taction/:titem"
                        component={(props) => this.decorate(WasmPluginsPage, props)}
                      />
                      <Route
                        path="/wasm-plugins/:taction"
                        component={(props) => this.decorate(WasmPluginsPage, props)}
                      />
                      <Route
                        path="/wasm-plugins"
                        component={(props) => this.decorate(WasmPluginsPage, props)}
                      />
                      <Route
                        path="/design"
                        component={(props) => this.decorate(AtomicDesignPage, props)}
                      />
                      <Route
                        path="/provider"
                        component={(props) => this.decorate(ProvidersDashboardPage, props)}
                      />
                      <Route
                        path="/admins"
                        component={(props) =>
                          this.decorate(U2FRegisterPage, {
                            ...props,
                            env: this.state.env,
                          })
                        }
                      />
                      <Route
                        path="/drafts"
                        component={(props) => this.decorate(DraftsPage, props)}
                      />
                      <Route component={(props) => this.decorate(NotFoundPage, props)} />
                    </Switch>
                  )}
                  {this.state.catchedError && (
                    <div
                      style={{
                        display: 'flex',
                        flexDirection: 'column',
                        justifyContent: 'center',
                        alignItems: 'center',
                        width: '100%',
                        height: '70vh',
                      }}
                    >
                      <img
                        src={this.state.env ? this.state.env.otoroshiLogo : ''}
                        className="logoOtoroshi"
                      />
                      <div
                        style={{
                          fontSize: 20,
                          marginBottom: 20,
                          marginTop: 20,
                        }}
                      >
                        Ooops, an error occurred
                      </div>
                      <p style={{ width: '50%' }}>{this.state.catchedError.message}</p>
                      <div style={{ marginTop: 20 }}>
                        <button
                          type="button"
                          className="btn btn-success"
                          onClick={(e) => {
                            this.setState(
                              {
                                catchedError: undefined,
                              },
                              window.history.back
                            );
                          }}
                        >
                          <i className="fas fa-arrow-left" /> back
                        </button>
                        <button
                          type="button"
                          className="btn btn-danger ms-2"
                          onClick={(e) => window.location.reload()}
                        >
                          <i className="fas fa-redo" /> reload
                        </button>
                      </div>
                    </div>
                  )}
                </div>
              </div>
            </div>
          </div>
          <Toasts />
        </SidebarContext.Provider>
      </Loader>
    );
  }
}

const BackOfficeAppContainerWithRouter = withRouter(BackOfficeAppContainer);

export class BackOfficeApp extends Component {
  render() {
    return (
      // See constant defined in app/env/Env.scala
      <Router basename="/bo/dashboard">
        <BackOfficeAppContainerWithRouter />
      </Router>
    );
  }
}

class GlobalTenantSelector extends Component {
  state = { tenants: ['default'], loading: false };

  componentDidMount() {
    this.forceUpdate();
    this.update();
  }

  update = () => {
    this.setState({ loading: true });
    BackOfficeServices.findAllTenants().then((rtenants) => {
      if (rtenants.length === 1) {
        window.localStorage.setItem('Otoroshi-Tenant', rtenants[0].id);
      }
      const tenants = rtenants.map((t) => {
        return {
          label: t.name,
          value: t.id,
        };
      });
      this.setState({ tenants, loading: false });
    });
  };

  onChange = (e) => {
    window.localStorage.setItem('Otoroshi-Tenant', e);

    setTimeout(() => window.location.reload(), 300);
  };

  handleClick = (e) => {
    e.preventDefault();
    if (!this.props.openedSidebar) {
      this.props.toggleSidebar(true);
    }
  };
  render() {
    if (
      window.__otoroshi__env__latest.bypassUserRightsCheck ||
      window.__otoroshi__env__latest.userAdmin
    ) {
      return null;
    }
    if (this.state.tenants.length < 2) {
      return null;
    }

    return (
      <ul className="nav flex-column nav-sidebar mt-3">
        <li className={`nav-item mt-0 ${this.props.openedSidebar ? 'nav-item--open' : ''}`}>
          <a
            className="nav-link"
            data-toggle="tooltip"
            data-placement="top"
            title="Change the tenant"
            href="/bo/dashboard/"
            onClick={(e) => this.handleClick(e)}
          >
            <i className="fas fa-building"></i>
            {this.props.openedSidebar && (
              <div className="global-tenant-selector">
                <NgSelectRenderer
                  id="tenants"
                  ngOptions={{ spread: true }}
                  value={window.localStorage.getItem('Otoroshi-Tenant') || 'default'}
                  options={this.state.tenants}
                  onChange={this.onChange}
                  style={{ width: '200px' }}
                />
              </div>
            )}
          </a>
        </li>
      </ul>
    );
  }
}
