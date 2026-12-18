import React, { useEffect, useState } from 'react';
import { Link } from 'react-router-dom';
import { nextClient } from '../../services/BackOfficeServices';
import { NgForm } from '../../components/nginputs';
import InfoCollapse from '../../components/InfoCollapse';
import { FeedbackButton } from '../RouteDesigner/FeedbackButton';
import SimpleLoader from './SimpleLoader';
import { useDraftOfAPI } from './hooks';
import { VersionBadge } from './DraftOnly';
import {
  adoptingApi,
  effectiveDomains,
  isLiveApi,
  notAdoptableBecause,
  selectorMatches,
  useApis,
} from '../../components/ApiAdoption';

const EMPTY = { ids: [], selector: { tags: [], metadata: {} }, mount: false };

// the routes offered to the api: the ones it can adopt (written for the apis only, in its tenant and its teams) that no
// other api names, and the ones it already names, whatever they became, so that they keep their label
const adoptableBy = (api, routes, apis, named) =>
  (routes || []).filter(
    (route) =>
      named.includes(route.id) ||
      (!notAdoptableBecause(api, route) &&
        !(apis || []).some(
          (other) =>
            other.id !== api.id && ((other.external_routes || {}).ids || []).includes(route.id)
        ))
  );

const schemaOf = (options) => ({
  ids: {
    type: 'array-select',
    label: 'Routes',
    props: {
      placeholder: options.length === 0 ? 'No route can be adopted by this api' : 'Select a route',
      options: options.map((route) => ({
        value: route.id,
        label: `${route.name} · ${(route.frontend?.domains || [])[0] || route.id}`,
      })),
    },
  },
  selector: {
    type: 'form',
    label: 'Selector',
    schema: {
      tags: {
        type: 'array',
        label: 'Tags',
        props: { placeholder: 'A tag every route must have' },
      },
      metadata: {
        type: 'object',
        label: 'Metadata',
      },
    },
    flow: ['tags', 'metadata'],
  },
  mount: {
    type: 'box-bool',
    label: 'Mount under the api',
    props: {
      description:
        'The adopted routes answer under the base url of the api, as its endpoints: their paths after the domain and the context path of the api, its strip context path applied, their own hosts left out. Otherwise they answer on their own domains and paths, the ones a gitops source gave them or that clients already call.',
    },
  },
});

const FLOW = ['ids', 'selector', 'mount'];

const CELL = {
  padding: '6px 8px',
  borderBottom: '1px solid var(--border-color)',
  textAlign: 'left',
};

// what the api adopts, in a sentence
const summary = (value) => {
  const ids = value.ids || [];
  const tags = value.selector?.tags || [];
  const metadata = Object.entries(value.selector?.metadata || {});
  const parts = [];
  if (ids.length > 0) parts.push(`${ids.length} route${ids.length > 1 ? 's' : ''} named by id`);
  if (tags.length > 0 || metadata.length > 0)
    parts.push(
      `the routes having ${[...tags.map((tag) => `the tag '${tag}'`), ...metadata.map(([k, v]) => `the metadata ${k}=${v}`)].join(' and ')}`
    );
  if (parts.length === 0) return 'This api adopts no route.';
  return `This api adopts ${parts.join(', and ')}${
    value.mount ? ', mounted under its base url' : ', on their own domains and paths'
  }.`;
};

// the page of the routes the api adopts, in the api gateway section of the sidebar of the api
export function AdoptedRoutesPage(props) {
  const { item, updateItem, isDraft } = useDraftOfAPI();

  useEffect(() => {
    props.setTitle({
      value: 'Adopted routes',
      noThumbtack: true,
      children: <VersionBadge />,
    });
  }, []);

  if (!item) return <SimpleLoader />;

  return <AdoptedRoutes item={item} updateItem={updateItem} isDraft={isDraft} />;
}

// the stored routes the api adopts without owning them (external_routes, #3014): named by their ids, or taken by a
// selector on their tags and their metadata, and how each one is served
export function AdoptedRoutes({ item, updateItem, isDraft }) {
  const apis = useApis();
  const [routes, setRoutes] = useState(undefined);
  const [value, setValue] = useState(item.external_routes || EMPTY);

  useEffect(() => setValue(item.external_routes || EMPTY), [item.external_routes]);

  useEffect(() => {
    nextClient
      .forEntityNext(nextClient.ENTITIES.ROUTES)
      .findAll()
      .then((res) => setRoutes(Array.isArray(res) ? res : []))
      .catch(() => setRoutes([]));
  }, []);

  const liveApi = (apis || []).find((api) => api.id === item.id);
  const named = (value.ids || []).filter((id) => !!id);
  const taken = (routes || []).filter(
    (route) => named.includes(route.id) || selectorMatches(value.selector, route)
  );
  const missing = named.filter((id) => !(routes || []).some((route) => route.id === id));
  const changed = JSON.stringify(value) !== JSON.stringify(item.external_routes || EMPTY);

  // the urls the routes answer on with what the form holds, and what is worth a warning about them: a route answering
  // outside the base url of the api while not mounted, two routes answering on the same url once mounted
  const withForm = { ...item, external_routes: value };
  const urls = Object.fromEntries(
    taken.map((route) => [route.id, effectiveDomains(withForm, route)])
  );
  const base = `${item.domain || ''}${item.contextPath || ''}`;
  const warningOf = (route) => {
    if (!value.mount) {
      return urls[route.id].some((url) => !url.startsWith(base))
        ? `Answers outside the base url of the api (${base})`
        : null;
    }
    const twin = taken.find(
      (other) => other.id !== route.id && urls[other.id].some((url) => urls[route.id].includes(url))
    );
    return twin ? `Answers on the same url as ${twin.name}` : null;
  };

  const stateOf = (route) => {
    const reason = notAdoptableBecause(item, route);
    if (reason) return { color: 'secondary', text: `Not adopted: ${reason}` };
    const adopting = apis ? adoptingApi(route, apis) : undefined;
    if (adopting && adopting.id === item.id)
      return { color: 'success', text: 'Served with the plans of this api' };
    if (adopting) return { color: 'danger', text: `Adopted by the api ${adopting.name}` };
    if (!isLiveApi(liveApi))
      return { color: 'warning', text: 'Not served until the api is published' };
    return { color: 'warning', text: 'Not served until this version is deployed' };
  };

  return (
    <div>
      <InfoCollapse title="What is an adopted route?">
        <p>
          An adopted route is a route <strong>written by another team</strong>, or by a gitops
          source, that this api serves <strong>with its plans</strong>: the consumers its plans
          identify, its subscriptions and its quotas apply to every call. The frontend, the backend
          and the plugins of the route stay the ones its team wrote, the domain and the context path
          of the api do not apply to it.
        </p>
        <p>
          Only a route marked <strong>for the apis only</strong> by its team, located in the tenant
          of the api, is adopted, whatever its teams: the route is often written by a technical team
          that is not the team of the api. It is not served while the api is not published. A route
          is adopted by one api: naming a route another api names is refused. Like the endpoints,
          the adopted routes are edited in the draft and put in production by a deploy.
        </p>
      </InfoCollapse>

      {isDraft ? (
        <>
          <NgForm
            schema={schemaOf(adoptableBy(item, routes, apis, named))}
            flow={FLOW}
            value={value}
            onChange={(v) => setValue({ ...EMPTY, ...v })}
          />
          <div className="d-flex justify-content-end mb-3">
            <FeedbackButton
              type="success"
              className="btn-sm"
              disabled={!changed}
              onPress={() => updateItem({ ...item, external_routes: value })}
              text="Save the adopted routes"
            />
          </div>
        </>
      ) : (
        <p>{summary(value)} Edit them in the draft.</p>
      )}

      {routes && (taken.length > 0 || missing.length > 0) && (
        // no bootstrap table here: its white background is unreadable with the dark theme
        <table className="mt-2" style={{ width: '100%', color: 'var(--text)' }}>
          <thead>
            <tr>
              <th style={CELL}>Route</th>
              <th style={CELL}>Domains</th>
              <th style={CELL}>Answers on</th>
              <th style={CELL}>Taken by</th>
              <th style={CELL}>State</th>
            </tr>
          </thead>
          <tbody>
            {taken.map((route) => {
              const state = stateOf(route);
              return (
                <tr key={route.id}>
                  <td style={CELL}>
                    <Link to={`/routes/${route.id}?tab=informations`}>{route.name}</Link>
                  </td>
                  <td style={CELL}>{(route.frontend?.domains || []).join(', ')}</td>
                  <td style={CELL}>{urls[route.id].join(', ')}</td>
                  <td style={CELL}>{named.includes(route.id) ? 'its id' : 'the selector'}</td>
                  <td style={CELL}>
                    <span className={`badge bg-${state.color}`}>{state.text}</span>
                    {warningOf(route) && (
                      <span className="badge bg-warning ms-1" title={warningOf(route)}>
                        <i className="fas fa-exclamation-triangle me-1" />
                        {warningOf(route)}
                      </span>
                    )}
                  </td>
                </tr>
              );
            })}
            {missing.map((id) => (
              <tr key={id}>
                <td style={CELL}>{id}</td>
                <td style={CELL}>-</td>
                <td style={CELL}>-</td>
                <td style={CELL}>its id</td>
                <td style={CELL}>
                  <span className="badge bg-secondary">No such route yet</span>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </div>
  );
}
