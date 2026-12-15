import React, { useEffect, useRef, useState } from 'react';
import { Link, useHistory, useParams } from 'react-router-dom';
import { Table } from '../../components/inputs';
import { nextClient } from '../../services/BackOfficeServices';
import { firstLetterUppercase } from '../../util';
import Loader from '../../components/Loader';
import InfoCollapse from '../../components/InfoCollapse';

const FIELDS_SELECTOR = 'otoroshi-fields-selector';

const CORE_FIELDS = [
  'id',
  'name',
  'description',
  'tags',
  'metadata',
  'enabled',
  'groups',
  'frontend',
  'backend',
  'plugins',
  // 'created at',
  'metadata.updated_at',
  'metadata.created_at',
];

export function RoutesTable(props) {
  const params = useParams();
  const history = useHistory();

  const [groups, setGroups] = useState([]);
  const [queryFilters, setQueryFilters] = useState(undefined);

  const [loading, setLoading] = useState(true);
  const [fields, setFields] = useState({
    name: true,
    description: true,
    enabled: true,
    frontend: true,
    backend: true,
    groups: true,
    'metadata.updated_at': true,

    id: false,
    tags: false,
    metadata: false,
    plugins: false,
    'created at': false,
    'metadata.created_at': false,
  });

  const domainColumn = {
    title: 'Frontend',
    filterId: 'frontend.domains.0',
    cell: (item, a) => {
      return (
        <>
          {item.frontend.domains[0] || '-'}{' '}
          {item.frontend.domains.length > 1 && (
            <span
              className="badge bg-secondary"
              style={{ cursor: 'pointer' }}
              title={item.frontend.domains.map((v) => ` - ${v}`).join('\n')}
            >
              {item.frontend.domains.length - 1} more
            </span>
          )}
        </>
      );
    },
  };

  const targetColumn = {
    title: 'Backend',
    filterId: 'backend.targets.0.hostname',
    cell: (item) => {
      return (
        <>
          {item.backend.targets[0]?.hostname || '-'}{' '}
          {item.backend.targets.length > 1 && (
            <span
              className="badge bg-secondary"
              style={{ cursor: 'pointer' }}
              title={item.backend.targets
                .map((v) => ` - ${v.tls ? 'https' : 'http'}://${v.hostname}:${v.port}`)
                .join('\n')}
            >
              {item.backend.targets.length - 1} more
            </span>
          )}
        </>
      );
    },
  };

  const exposedColumn = {
    title: 'Enabled',
    id: 'enabled',
    style: { textAlign: 'center', width: 90 },
    notFilterable: true,
    cell: (_, item) =>
      item.enabled ? (
        <span className="fas fa-check-circle" style={{ color: 'var(--color-green)' }} />
      ) : (
        <span className="fas fa-times" style={{ color: 'var(--color-red)' }} />
      ),
  };

  const updatedAtColumn = {
    title: 'Updated',
    filterId: 'metadata.updated_at',
    id: 'metadata.updated_at',
    style: { textAlign: 'center', width: 160 },
    notFilterable: true,
    cell: (_, item) => formatFieldDate(item.metadata.updated_at),
  };

  const formatFieldDate = (value) => {
    const date = new Date(value);

    if ((date instanceof Date) & !isNaN(date)) {
      return (
        <span>
          {date.toLocaleDateString()} - {date.toLocaleTimeString()}
        </span>
      );
    } else {
      return '-';
    }
  };

  const createdAtColumn = {
    title: 'Created',
    filterId: 'metadata.created_at',
    id: 'metadata.created_at',
    style: { textAlign: 'center', width: 160 },
    notFilterable: true,
    cell: (_, item) => formatFieldDate(item.metadata.created_at),
  };

  const idColumn = {
    title: 'Id',
    content: (item) => item.id,
  };

  const descriptionColumn = {
    title: 'Description',
    content: (item) => item.description,
  };

  const tagsColumn = {
    title: 'Tags',
    content: (item) => (item.tags || []).join(','),
    notSortable: true,
  };

  const metadataColumn = {
    title: 'Metadata',
    content: (item) =>
      Object.entries(item.metadata || {})
        .map(([key, value]) => `${key}:${value}`)
        .join(' - '),
    notSortable: true,
  };

  const groupsColumn = {
    title: 'Groups',
    filterId: 'groups',
    content: (item) =>
      (Array.isArray(item.groups) ? item.groups : [])
        .map((group_id) => groups.find((g) => g.id === group_id)?.name || group_id)
        .join(','),
  };

  const pluginsColumn = {
    title: 'Plugins',
    content: (item) => item.plugins?.length || 0,
    notSortable: true,
    notFilterable: true,
  };

  const columns = [
    {
      title: 'Name',
      filterId: 'name',
      content: (item) => item.name,
      wrappedCell: (v, item, table) => {
        if (props.globalEnv && props.globalEnv.adminApiId === item.id) {
          return (
            <span
              title="This route is the API that drives the UI you're currently using. Without it, Otoroshi UI won't be able to work and anything that uses Otoroshi admin API too. You might not want to delete it"
              className="badge bg-danger"
            >
              {item.name}
            </span>
          );
        }
        if (item.api_only) {
          return (
            <>
              {item.name}
              <span
                className="badge bg-info ms-2"
                title="Written for the apis only: served once a published api adopts it, the plans of that api deciding who gets in. Not served otherwise"
              >
                API only
              </span>
            </>
          );
        }
        return item.name;
      },
    },
    idColumn,
    descriptionColumn,
    tagsColumn,
    metadataColumn,
    groupsColumn,
    pluginsColumn,
    domainColumn,
    targetColumn,
    exposedColumn,
    updatedAtColumn,
    createdAtColumn,
    ...Object.keys(fields)
      .filter((f) => !CORE_FIELDS.includes(f))
      .map((field) => ({
        title: firstLetterUppercase(field.split('.').slice(-1)[0]),
        filterId: firstLetterUppercase(field),
        content: (item) => {
          const value = field.split('.').reduce((r, k) => (r ? r[k] : {}), item);
          if (Array.isArray(value)) {
            return (value || []).map((r) => JSON.stringify(r, null, 2)).join(',');
          } else if (isAnObject(value)) {
            return Object.entries(value || {})
              .map(([key, value]) => `${key}:${JSON.stringify(value, null, 2)}`)
              .join(' - ');
          } else {
            return '' + value;
          }
        },
        notSortable: true,
        notFilterable: true,
      })),
  ].filter((c) => c && (fields[c.title?.toLowerCase()] || fields[c.filterId?.toLowerCase()]));

  const isAnObject = (v) => typeof v === 'object' && v !== null && !Array.isArray(v);

  const deleteItem = (item, table) => {
    if (props.globalEnv.adminApiId === item.id) {
      return window
        .newConfirm(
          `The route you're trying to delete is the Otoroshi Admin API that drives the UI you're currently using. Without it, Otoroshi UI won't be able to work and anything that uses Otoroshi admin API too. Do you really want to do that ?`
        )
        .then((ok1) => {
          if (ok1) {
            window.newConfirm(`Are you sure you really want to do that ?`).then((ok2) => {
              if (ok1 && ok2) {
                nextClient.remove(nextClient.ENTITIES.ROUTES, item).then(() => {
                  // table.update();
                });
              }
            });
          }
        });
    } else {
      return nextClient.remove(nextClient.ENTITIES.ROUTES, item).then(() => {
        // table.update();
      });
    }
  };

  const fetchItems = (paginationState) => {
    if (paginationState.filtered && paginationState.filtered.length > 0) {
      paginationState.filtered = paginationState.filtered.map((filter) => {
        if (filter.id === 'groups') {
          const value = filter.value;
          const fgroup = groups.filter(
            (g) => g.name.toLowerCase().indexOf(value.toLowerCase()) > -1
          );
          if (fgroup && fgroup.length > 0) {
            return { id: 'groups', value: fgroup.map((g) => g.id).join('|') };
          } else {
            return filter;
          }
        } else {
          return filter;
        }
      });
    }
    return nextClient.forEntityNext(nextClient.ENTITIES.ROUTES).findAllWithPagination({
      ...paginationState,
      fields: [
        'backend.targets',
        'enabled',
        'frontend.domains',
        'id',
        'name',
        'metadata',
        'api_only',
        ...Object.keys(fields).map((field) => (fields[field] ? field : undefined)),
      ].filter((c) => c),
    });
  };

  const fetchTemplate = () => nextClient.forEntityNext(nextClient.ENTITIES.ROUTES).template();

  const ref = useRef();

  const onFieldsChange = (fields) => {
    if (ref.current) {
      console.log('update table');
      ref.current.update();
    }

    saveFields(fields);
  };

  useEffect(() => {
    loadSearchParamsFromQuery();
    loadFields();
    loadGroups();
  }, []);

  const loadSearchParamsFromQuery = () => {
    const urlParams = new URLSearchParams(window.location.search);

    const rawSearch = urlParams.get('search');

    if (rawSearch) {
      try {
        setQueryFilters(
          Object.entries(JSON.parse(atob(rawSearch))).map(([id, value]) => ({ id, value }))
        );
      } catch (_) {}
    }
  };

  const loadFields = () => {
    try {
      const values = JSON.parse(localStorage.getItem(FIELDS_SELECTOR || '{}'));

      if (values.routes) setFields(values.routes);
    } catch (e) {
    } finally {
      setLoading(false);
    }
  };

  const loadGroups = () => {
    nextClient
      .forEntityNext(nextClient.ENTITIES.GROUPS)
      .findAll()
      .then((groups) => {
        setGroups(groups);
      });
  };

  const saveFields = (fields) => {
    try {
      const values = JSON.parse(localStorage.getItem(FIELDS_SELECTOR) || '{}');

      localStorage.setItem(
        FIELDS_SELECTOR,
        JSON.stringify({
          ...values,
          routes: fields,
        })
      );
    } catch (e) {
      // console.log(e);
    }
  };

  return (
    <Loader loading={loading}>
      <div className="designer">
        <InfoCollapse title="What is an HTTP Route?">
          <p>
            An HTTP Route is one of the <strong>core entities</strong> of Otoroshi's HTTP Gateway.
            It acts as a smart reverse proxy rule that sits between your clients and your backend
            services, giving you full control over every HTTP exchange passing through.
          </p>
          <p>
            As long as it speaks HTTP, you can do anything with it — Otoroshi handles the rest. Here
            are some examples of what you can achieve with routes:
          </p>
          <ul>
            <li>
              <strong>Expose a web application</strong> — put your frontend app behind Otoroshi and
              serve it on a custom domain with TLS termination.
            </li>
            <li>
              <strong>Publish and secure REST APIs</strong> — protect your backend APIs with API
              keys, OAuth2/JWT authentication, rate limiting, and quotas.
            </li>
            <li>
              <strong>Add security layers</strong> — enforce CORS policies, IP filtering, mTLS, HMAC
              signature verification, or any custom security policy through plugins.
            </li>
            <li>
              <strong>Transform requests and responses</strong> — rewrite headers, modify payloads,
              change paths, or adapt protocols on the fly.
            </li>
            <li>
              <strong>Monitor and audit traffic</strong> — every call passing through a route can be
              logged, audited, and exported to your analytics stack.
            </li>
            <li>
              <strong>Implement traffic management</strong> — canary deployments, A/B testing,
              blue/green routing, circuit breaking, and load balancing across multiple targets.
            </li>
          </ul>
          <p>
            Each route is fully configurable at runtime — no restart needed. You define{' '}
            <strong>how</strong> traffic comes in (frontend), <strong>where</strong> it goes
            (backend), and <strong>what happens</strong> along the way (plugins).
          </p>
        </InfoCollapse>
        <Table
          ref={ref}
          defaultFiltered={queryFilters}
          parentProps={{ params }}
          navigateTo={(item) => history.push(`/routes/${item.id}?tab=flow`)}
          navigateOnEdit={(item) => history.push(`/routes/${item.id}?tab=informations`)}
          selfUrl="routes"
          defaultTitle="Routes"
          itemName="Route"
          formSchema={null}
          formFlow={null}
          columns={columns}
          fields={fields}
          coreFields={CORE_FIELDS}
          addField={(fieldPath) => {
            const newFields = {
              ...fields,
              [fieldPath]: true,
            };
            setFields(newFields);
            onFieldsChange(newFields);
          }}
          removeField={(fieldPath) => {
            const { [fieldPath]: _, ...newFields } = fields;

            setFields(newFields);
            onFieldsChange(newFields);
          }}
          onToggleField={(column, enabled) => {
            const newFields = {
              ...fields,
              [column]: enabled,
            };
            onFieldsChange(newFields);
            setFields(newFields);
          }}
          deleteItem={(item) => deleteItem(item)}
          defaultSort="name"
          defaultSortDesc="true"
          fetchItems={fetchItems}
          fetchTemplate={fetchTemplate}
          showActions={true}
          showLink={false}
          extractKey={(item) => item.id}
          rowNavigation={true}
          hideAddItemAction={true}
          itemUrl={(i) => `/bo/dashboard/routes/${i.id}?tab=flow`}
          rawEditUrl={true}
          injectTopBar={() => (
            <div className="btn-group input-group-btn">
              <Link className="btn btn-primary btn-sm btn-cta" to={`routes/new?tab=informations`}>
                <i className="fas fa-plus-circle" /> Create new route
              </Link>
              {props.injectTopBar}
            </div>
          )}
        />
      </div>
    </Loader>
  );
}
