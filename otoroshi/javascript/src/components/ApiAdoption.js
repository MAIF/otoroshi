import React, { useEffect, useState } from 'react';
import { Link } from 'react-router-dom';
import { nextClient } from '../services/BackOfficeServices';

// the routes an api adopts without owning them (external_routes, #3014), as the proxy state does (Api.adoptions): only
// a route written for the apis only (api_only), located in the tenant of the api and in teams of the api only, is
// adopted. While its api is published or deprecated it is served with the plans of that api, otherwise it is not served

const loc = (entity) => entity?._loc || { tenant: 'default', teams: ['default'] };

const lower = (value) => (value || '').toLowerCase().trim();

export const isLiveApi = (api) =>
  !!api && api.enabled !== false && (api.state === 'published' || api.state === 'deprecated');

const selectorIsEmpty = (selector) =>
  !selector ||
  ((selector.tags || []).length === 0 && Object.keys(selector.metadata || {}).length === 0);

export const selectorMatches = (selector, route) =>
  !selectorIsEmpty(selector) &&
  (selector.tags || []).every((tag) => (route.tags || []).includes(tag)) &&
  Object.entries(selector.metadata || {}).every(([key, value]) => (route.metadata || {})[key] === value);

const sameTeams = (api, route) => {
  const apiTeams = (loc(api).teams || []).map(lower);
  return (
    apiTeams.includes('*') || (loc(route).teams || []).map(lower).every((team) => apiTeams.includes(team))
  );
};

// why a route an api names or selects is not adopted by it, or null when it can be
export const notAdoptableBecause = (api, route) => {
  if (!route.api_only) return 'not written for the apis only';
  if (lower(loc(route).tenant) !== lower(loc(api).tenant)) return 'located in another tenant';
  if (!sameTeams(api, route)) return 'located in teams the api is not in';
  return null;
};

export const takes = (api, route) =>
  ((api.external_routes || {}).ids || []).includes(route.id) ||
  selectorMatches((api.external_routes || {}).selector, route);

// the api serving a route: the first live api naming it by id, else the first one whose selector takes it, by id
export const adoptingApi = (route, apis) => {
  const live = (apis || [])
    .filter(isLiveApi)
    .filter((api) => !notAdoptableBecause(api, route))
    .sort((a, b) => a.id.localeCompare(b.id));
  return (
    live.find((api) => ((api.external_routes || {}).ids || []).includes(route.id)) ||
    live.find((api) => selectorMatches((api.external_routes || {}).selector, route))
  );
};

// the apis, shared by the components of the page: a form rebuilds its renderers on every change, which mounts them
// again. They start from what was read last, and read the apis again when it is older than a few seconds, so that the
// state of a route does not blink at every letter typed in its form
let apisCache = { apis: undefined, at: 0, pending: undefined };

function readApis() {
  if (apisCache.pending) return apisCache.pending;
  if (apisCache.apis && Date.now() - apisCache.at < 10000) return Promise.resolve(apisCache.apis);
  apisCache.pending = nextClient
    .forEntityNext(nextClient.ENTITIES.APIS)
    .findAll()
    .then((res) => (Array.isArray(res) ? res : []))
    .catch(() => [])
    .then((apis) => {
      apisCache = { apis, at: Date.now(), pending: undefined };
      return apis;
    });
  return apisCache.pending;
}

export function useApis() {
  const [apis, setApis] = useState(apisCache.apis);
  useEffect(() => {
    let mounted = true;
    readApis().then((read) => {
      if (mounted) setApis(read);
    });
    return () => {
      mounted = false;
    };
  }, []);
  return apis;
}

export const API_ONLY_HELP =
  'Written for the apis only: the route is served once a published api adopts it (by its id, or by a selector on its tags and its metadata), and the plans of that api decide who gets in. It is not served otherwise.';

// the badge of a route in the title of the route designer
export function RouteAdoptionBadge({ route }) {
  const apis = useApis();
  if (!route || !route.api_only || !apis) return null;
  const api = adoptingApi(route, apis);
  return api ? (
    <span
      className="badge bg-info ms-2"
      style={{ fontSize: '.8rem', verticalAlign: 'middle' }}
      title={`Adopted by the api '${api.name}': its plans decide who gets in, on top of the plugins of the route`}
    >
      <i className="fas fa-lock me-1" />
      API only · {api.name}
    </span>
  ) : (
    <span
      className="badge bg-warning ms-2"
      style={{ fontSize: '.8rem', verticalAlign: 'middle' }}
      title="Written for the apis only, and adopted by no published api: the route is not served"
    >
      <i className="fas fa-ban me-1" />
      API only · not served
    </span>
  );
}

// a message in the colors of the theme, a stripe of its color on its left: the alerts of bootstrap are not readable in
// the dark theme
function Notice({ color, children }) {
  return (
    <div className="sub-container sub-container__bg-color mb-0" style={{ borderLeft: `4px solid ${color}` }}>
      {children}
    </div>
  );
}

// the state of a route written for the apis only, in the informations of the route designer
export function RouteAdoptionState({ route }) {
  const apis = useApis();
  if (!route || !route.api_only) return null;
  if (!apis) return null;
  const api = adoptingApi(route, apis);
  const pending = apis.filter((a) => !isLiveApi(a) && takes(a, route) && !notAdoptableBecause(a, route));
  if (api) {
    return (
      <Notice color="var(--color-primary)">
        <p className="mb-2">
          <i className="fas fa-lock me-2" />
          This route is <strong>adopted by the api</strong>{' '}
          <Link to={`/apis/${api.id}`}>{api.name}</Link> ({api.state}).
        </p>
        <p className="mb-0">
          The <strong>plans of that api decide who gets in</strong>: the consumers it identifies (api keys,
          tokens, client certificates), its subscriptions and its quotas apply to every call, on top of the
          plugins of this route. Its frontend, its backend and its plugins stay the ones written here.
        </p>
      </Notice>
    );
  }
  return (
    <Notice color="rgb(249, 176, 0)">
      <p className="mb-2">
        <i className="fas fa-ban me-2" />
        This route is <strong>not served</strong>: no published api adopts it.
      </p>
      <p className="mb-0">
        An api adopts it by naming it, or by a selector on its tags and its metadata, in its Adopted routes page (API
        Gateway section). The api has to be located in the tenant and in every team of this route.
        {pending.length > 0 && (
          <>
            {' '}
            Taken by {pending.map((a, i) => (
              <span key={a.id}>
                {i > 0 && ', '}
                <Link to={`/apis/${a.id}`}>{a.name}</Link> ({a.state})
              </span>
            ))}
            , not published yet.
          </>
        )}
      </p>
    </Notice>
  );
}
