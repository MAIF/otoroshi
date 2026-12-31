import React, { useEffect, useMemo, useState } from 'react';
import { Link, useHistory, useLocation, useParams } from 'react-router-dom';
import { NgForm, NgSelectRenderer } from '../../components/nginputs';
import { Button } from '../../components/Button';
import { FeedbackButton } from '../RouteDesigner/FeedbackButton';
import PageTitle from '../../components/PageTitle';
import { Row } from '../../components/Row';
import { ArrayInput, NumberInput, Table } from '../../components/inputs';
import { RestrictionPath } from '../../components/Restrictions';
import NgClientCredentialTokenEndpoint from '../../forms/ng_plugins/NgClientCredentialTokenEndpoint';
import SimpleLoader from './SimpleLoader';
import { PluginsChainDrawer } from '../../components/PluginsChainDrawer';
import { useDraftOfAPI, historyPush } from './hooks';
import { VersionBadge } from './DraftOnly';
import { listImpactedSubscriptions } from '../../services/BackOfficeServices';
import { v4 } from 'uuid';
import ApikeyCalls from '../../forms/ng_plugins/ApikeyCalls';
import { findAuthConfigById } from '../../services/BackOfficeServices';
import { JwtVerifierLauncher } from '../../forms/wizards/JwtVerifierLauncher';
import { SelectorWizardLauncher } from '../../forms/wizards/SelectorWizardLauncher';
import { NewSubscription } from './Subscriptions';
import { Header } from '../../components/wizardframe';
import { ThrottlingStrategy } from '../ServiceApiKeysPage';

const STATUS_BADGES = {
  staging: { label: 'Staging', cls: 'api-status-started' },
  published: { label: 'Published', cls: 'api-status-published' },
  deprecated: { label: 'Deprecated', cls: 'api-status-deprecated' },
  closed: { label: 'Closed', cls: 'api-status-removed' },
};

const CURRENCIES = [
  { code: 'EUR', name: 'Euro', symbol: '€' },
  { code: 'USD', name: 'United States Dollar', symbol: '$' },
  { code: 'GBP', name: 'British Pound Sterling', symbol: '£' },
  { code: 'JPY', name: 'Japanese Yen', symbol: '¥' },
  { code: 'CHF', name: 'Swiss Franc', symbol: 'CHF' },
  { code: 'AUD', name: 'Australian Dollar', symbol: 'A$' },
  { code: 'CAD', name: 'Canadian Dollar', symbol: 'C$' },
  { code: 'CNY', name: 'Chinese Yuan Renminbi', symbol: '¥' },
  { code: 'SEK', name: 'Swedish Krona', symbol: 'kr' },
  { code: 'NZD', name: 'New Zealand Dollar', symbol: 'NZ$' },
  { code: 'MXN', name: 'Mexican Peso', symbol: '$' },
  { code: 'SGD', name: 'Singapore Dollar', symbol: 'S$' },
  { code: 'HKD', name: 'Hong Kong Dollar', symbol: 'HK$' },
  { code: 'NOK', name: 'Norwegian Krone', symbol: 'kr' },
  { code: 'KRW', name: 'South Korean Won', symbol: '₩' },
  { code: 'TRY', name: 'Turkish Lira', symbol: '₺' },
  { code: 'INR', name: 'Indian Rupee', symbol: '₹' },
  { code: 'RUB', name: 'Russian Ruble', symbol: '₽' },
  { code: 'BRL', name: 'Brazilian Real', symbol: 'R$' },
  { code: 'ZAR', name: 'South African Rand', symbol: 'R' },
];

const ACCESS_MODE_LABELS = {
  keyless: 'Keyless',
  apikey: 'API Key',
  mtls: 'mTLS',
  oauth2: 'OAuth2',
  jwt: 'JWT',
};

const DAY_IN_MS = 24 * 60 * 60 * 1000;

const ApiKeysConstants = {
  schema: {
    clientNamePattern: {
      type: 'string',
      label: 'ApiKey Name Pattern',
    },
    description: {
      type: 'string',
      label: 'ApiKey description',
      props: {
        help: 'A useful description for this apikey',
        placeholder: `A useful description for this apikey`,
      },
    },
    validUntil: {
      type: 'date',
      label: 'Valid until',
      props: {
        help: 'Auto disable apikey after this date',
      },
    },
    // stored in milliseconds, edited in days. An empty field is no validity, not a validity of 0
    validity: {
      renderer: (props) => (
        <NumberInput
          label="Validity"
          help="How long a key of the plan is valid, counted from the first time it is enabled: the creation of an enabled subscription, or its confirmation. Combined with Valid until, the key expires at the earlier of the two. From then on the expiry of the key is its own: write the Valid until of the key to renew it. Empty: every key gets Valid until."
          suffix="days"
          min={0}
          step="any"
          placeholder="90"
          value={props.value ? props.value / DAY_IN_MS : ''}
          onChange={(days) => props.onChange(days > 0 ? Math.round(days * DAY_IN_MS) : null)}
        />
      ),
    },
    readOnly: {
      type: 'bool',
      label: 'Read only',
      props: {
        placeholder: 'The ApiKey is read only',
        help: 'If the API key is in read only mode, every request done with this api key will only work for GET, HEAD, OPTIONS verbs',
      },
    },
    allowClientIdOnly: {
      type: 'bool',
      label: 'Allow pass by clientid only',
      props: {
        placeholder: 'Allow pass by clientid only',
        help: 'Here you allow client to only pass client id in a specific header in order to grant access to the underlying api',
      },
    },
    constrainedServicesOnly: {
      type: 'bool',
      label: 'Constrained services only',
      props: {
        help: 'This apikey can only be used on services using apikey routing constraints',
      },
    },
    restrictions: {
      type: 'form',
      label: 'Restrictions',
      schema: {
        enabled: { type: 'boolean', label: 'Enabled' },
        allowLast: { type: 'boolean', label: 'Allow last' },
        allowed: {
          renderer: (props) => (
            <ArrayInput
              label="Allowed"
              value={props.value}
              help="Allowed paths"
              component={RestrictionPath}
              defaultValue={{ method: '*', path: '/.*' }}
              onChange={props.onChange}
            />
          ),
        },
        forbidden: {
          renderer: (props) => (
            <ArrayInput
              label="Forbidden"
              value={props.value}
              help="Forbidden paths"
              component={RestrictionPath}
              defaultValue={{ method: '*', path: '/.*' }}
              onChange={props.onChange}
            />
          ),
        },
        notFound: {
          renderer: (props) => (
            <ArrayInput
              label="Not Found"
              value={props.value}
              help="Not found paths"
              component={RestrictionPath}
              defaultValue={{ method: '*', path: '/.*' }}
              onChange={props.onChange}
            />
          ),
        },
      },
      flow: ['enabled', 'allowLast', 'allowed', 'forbidden', 'notFound'],
    },
    rotation: {
      type: 'form',
      label: 'Rotation',
      schema: {
        enabled: {
          type: 'bool',
          label: 'Enabled',
          props: { help: 'Enabled automatic apikey secret rotation' },
        },
        rotationEvery: {
          type: 'number',
          label: 'Rotation every',
          props: {
            placeholder: 'rotate secrets every',
            suffix: 'hours',
            help: 'rotate secrets every',
          },
        },
        gracePeriod: {
          type: 'number',
          label: 'Grace period',
          props: {
            placeholder: 'period when both secrets can be used',
            suffix: 'hours',
            help: 'period when both secrets can be used',
          },
        },
        nextSecret: {
          type: 'string',
          label: 'Next client secret',
          props: { disabled: true },
        },
      },
      flow: ['enabled', 'rotationEvery', 'gracePeriod', 'nextSecret'],
    },
    metadata: {
      type: 'object',
      label: 'Metadata',
      props: {
        placeholderKey: 'Metadata Name',
        placeholderValue: 'Metadata value',
        help: 'Some useful metadata',
      },
    },
    tags: {
      type: 'array',
      label: 'Tags',
      props: {
        placeholder: 'admin',
        help: 'The tags assigned to this apikey',
      },
    },
  },
};

const AccessModePluginConfigurationForm = {
  apikey: {
    schema: ApikeyCalls.config_schema,
    flow: ApikeyCalls.config_flow,
  },
  jwt: {
    schema: {
      // the restrictions of the apikey of each consumer of the plan
      restrictions: ApiKeysConstants.schema.restrictions,
      verifier: {
        label: 'JWT verifier',
        type: 'JwtVerifierWizard',
        props: {
          componentLauncher: JwtVerifierLauncher,
          componentsProps: {
            allowedNewStrategy: 'Generate',
          },
        },
      },
      client_id_path: {
        type: 'string',
        label: 'Client id claim',
        help: 'Claim holding the client id of the consumer. A json path such as $.azp works too.',
        props: { placeholder: 'client_id' },
      },
      subscription_required: {
        type: 'bool',
        label: 'Subscription required',
        help: 'Only serve the consumers with an enabled subscription to this plan, whose client id is the one they call with: the others get a 401, and no apikey is ever created for them. Disabled, every valid token (or certificate) is a consumer of the plan.',
      },
      create_if_missing: {
        type: 'bool',
        label: 'Create the apikey if missing',
        visible: (props) => !props?.subscription_required,
        help: 'Persist the apikey this plan builds for a client id that has none yet, so it shows up in the apikeys page and can be edited like any other. When disabled, that apikey only lives for the duration of the call. Either way the caller is identified, served, and its consumption counted.',
      },
    },
    flow: [
      'verifier',
      'client_id_path',
      'subscription_required',
      'create_if_missing',
      'restrictions',
    ],
  },
  'oauth2-local': {
    schema: NgClientCredentialTokenEndpoint.config_schema,
    flow: NgClientCredentialTokenEndpoint.config_flow,
  },
  'oauth2-remote': {
    schema: {
      // the restrictions of the apikey of each consumer of the plan
      restrictions: ApiKeysConstants.schema.restrictions,
      verifier: {
        label: 'Authentication module',
        type: 'AuthenticationWizard',
        props: {
          componentLauncher: SelectorWizardLauncher,
          componentsProps: {
            entityName: 'Authentication configuration',
            entityField: 'authentication',
            findById: findAuthConfigById,
          },
        },
      },
      client_id_path: {
        type: 'string',
        label: 'Client id claim',
        help: 'Claim holding the client id of the consumer. Identity providers put it in client_id, azp or cid depending on the vendor.',
        props: { placeholder: 'client_id' },
      },
      issuer: {
        type: 'string',
        label: 'Expected issuer',
        help: 'The iss a token must carry, exactly: the issuer of the discovery document of the authorization server. Without an expected issuer nor accepted audiences, any token signed with the keys of the module is accepted, the ones issued for other clients, other apis or other tenants of the same server included.',
        placeholder: 'https://idp.example.com/realms/my-realm',
      },
      audiences: {
        type: 'array',
        label: 'Accepted audiences',
        help: 'A token must carry at least one of them in its aud claim. Leave empty to accept any audience.',
        placeholder: 'my-api',
      },
      fetch_user: {
        type: 'bool',
        label: 'Fetch the user profile',
        help: 'Call the userinfo endpoint of the module and store the profile of the token holder in a metadata of the apikey. The call stays a consumer call: no user session is attached to it.',
      },
      user_metadata_key: {
        type: 'string',
        label: 'Metadata key of the user profile',
        visible: (props) => props?.fetch_user,
        props: { placeholder: 'user_profile' },
      },
      subscription_required: {
        type: 'bool',
        label: 'Subscription required',
        help: 'Only serve the consumers with an enabled subscription to this plan, whose client id is the one they call with: the others get a 401, and no apikey is ever created for them. Disabled, every valid token (or certificate) is a consumer of the plan.',
      },
      create_if_missing: {
        type: 'bool',
        label: 'Create the apikey if missing',
        visible: (props) => !props?.subscription_required,
        help: 'Persist the apikey this plan builds for a client id that has none yet, so it shows up in the apikeys page and can be edited like any other. When disabled, that apikey only lives for the duration of the call. Either way the caller is identified, served, and its consumption counted.',
      },
    },
    flow: [
      'verifier',
      'client_id_path',
      'issuer',
      'audiences',
      'fetch_user',
      'user_metadata_key',
      'subscription_required',
      'create_if_missing',
      'restrictions',
    ],
  },
  mtls: {
    schema: {
      // the restrictions of the apikey of each consumer of the plan
      restrictions: ApiKeysConstants.schema.restrictions,
      trusted_ca_refs: {
        type: 'array-select',
        label: 'Trusted authorities',
        help: 'The CA certificates of the store that must have signed the client certificate: its chain has to lead to one of them, whatever the trust store of the TLS handshake, which trusts every certificate of the store and the CAs of the JDK by default. A revoked or deleted authority refuses every certificate. Empty: the authorities that the organization of the api can read.',
        props: {
          optionsFrom: '/bo/api/proxy/api/certificates',
          optionsTransformer: (certificates) =>
            (certificates || [])
              .filter((certificate) => certificate.ca)
              .map((certificate) => ({ label: certificate.name, value: certificate.id })),
        },
      },
      regex_subject_dns: {
        type: 'array',
        label: 'Subject DN patterns',
        help: 'Regex patterns the subject DN of the client certificate may match. Leave both lists empty to accept any certificate of the trusted authorities.',
        props: { placeholder: '.*CN=my-client.*' },
      },
      regex_issuer_dns: {
        type: 'array',
        label: 'Issuer DN patterns',
        help: 'Regex patterns the issuer DN of the client certificate may match. An issuer DN is only text that anyone can write in a certificate of their own: use the trusted authorities to tie the plan to its CA.',
        props: { placeholder: '.*CN=my-ca.*' },
      },
      dn_match: {
        type: 'dots',
        label: 'Patterns to match',
        help: 'How the two lists of patterns combine. Both lists must match: a certificate has to match every list that is not empty. Either list may match: one of them is enough. An empty list is ignored either way.',
        props: {
          defaultValue: 'any',
          options: [
            { label: 'Both lists must match', value: 'all' },
            { label: 'Either list may match', value: 'any' },
          ],
        },
      },
      client_id_field: {
        type: 'string',
        label: 'Client id DN attribute',
        help: 'DN attribute holding the client id, UID or CN for instance. Left empty, the identity is derived from the whole subject and the serial number. A certificate missing the named attribute is rejected.',
        props: { placeholder: 'UID' },
      },
      subscription_required: {
        type: 'bool',
        label: 'Subscription required',
        help: 'Only serve the consumers with an enabled subscription to this plan, whose client id is the one they call with: the others get a 401, and no apikey is ever created for them. Disabled, every valid token (or certificate) is a consumer of the plan.',
      },
      create_if_missing: {
        type: 'bool',
        label: 'Create the apikey if missing',
        visible: (props) => !props?.subscription_required,
        help: 'Persist the apikey this plan builds for a client id that has none yet, so it shows up in the apikeys page and can be edited like any other. When disabled, that apikey only lives for the duration of the call. Either way the caller is identified, served, and its consumption counted.',
      },
    },
    flow: [
      'trusted_ca_refs',
      'regex_subject_dns',
      'regex_issuer_dns',
      'dn_match',
      'client_id_field',
      'subscription_required',
      'create_if_missing',
      'restrictions',
    ],
  },
  keyless: {
    schema: {
      // the restrictions of the apikey of each consumer of the plan
      restrictions: ApiKeysConstants.schema.restrictions,
      expr: {
        type: 'string',
        label: 'Consumer expression',
        help: 'Expression building the consumer identity of a public call, so that the quotas of this plan apply without any credential. Defaults to ${req.ip}. Beware that a missing header resolves to no-header-<field>, which puts every such caller on one shared quota: use an empty default like ${req.headers.x-consumer:} to reject those calls instead.',
        props: { placeholder: '${req.ip}' },
      },
      create_if_missing: {
        type: 'bool',
        label: 'Create the apikey if missing',
        help: 'Persist the apikey this plan builds for a client id that has none yet, so it shows up in the apikeys page and can be edited like any other. When disabled, that apikey only lives for the duration of the call. Either way the caller is identified, served, and its consumption counted.',
      },
    },
    flow: ['expr', 'create_if_missing', 'restrictions'],
  },
  public: {
    schema: {},
    flow: [],
  },
};

function AccessModeConfigurationTypeSelector({ onChange, value, onEdit }) {
  return (
    <Row title="Type">
      <div
        style={{
          display: 'grid',
          gridTemplateColumns: '1fr 1fr',
          gap: '8px',
          margin: '8px',
        }}
      >
        {[
          {
            id: 'keyless',
            key: 'Keyless',
            icon: 'fa-lock-open',
            text: 'Open access without authentication. Clients call freely without credentials.',
          },
          //{
          //  id: 'public',
          //  key: 'Public',
          //  icon: 'fa-globe',
          //  text: 'Available to all developers. Subscribe directly from the portal without approval.',
          //},
          {
            id: 'apikey',
            key: 'API Key',
            icon: 'fa-key',
            text: 'Unique key in headers or query params. Enables rate limiting and usage tracking.',
          },
          {
            id: 'jwt',
            key: 'JWT',
            icon: 'fa-id-badge',
            text: 'Signed JSON Web Token validated against a trusted issuer to verify identity.',
          },
          {
            id: 'mtls',
            key: 'mTLS',
            icon: 'fa-certificate',
            text: "Mutual TLS — both client and gateway verify each other's certificate.",
          },
          {
            id: 'oauth2-local',
            key: 'OAuth2 Local',
            icon: 'fa-shield-halved',
            text: 'Client credentials flow with a local authorization server.',
          },
          {
            id: 'oauth2-remote',
            key: 'OAuth2 Remote',
            icon: 'fa-shield',
            text: 'Client credentials flow with a remote external authorization server.',
          },
        ].map(({ key, text, id, icon }) => {
          const selected = value === id;
          return (
            <button
              type="button"
              key={id}
              onClick={() => onChange(id)}
              style={{
                background: selected
                  ? 'color-mix(in srgb, var(--color-primary) 12%, transparent)'
                  : 'rgba(255,255,255,0.03)',
                border: `1px solid ${selected ? 'var(--color-primary)' : 'var(--border-color)'}`,
                borderRadius: '10px',
                padding: '12px 14px',
                textAlign: 'left',
                cursor: 'pointer',
                transition: 'all 150ms ease',
              }}
              onMouseEnter={(e) => {
                if (!selected)
                  e.currentTarget.style.border = '1px solid var(--border-color-strong)';
              }}
              onMouseLeave={(e) => {
                if (!selected) e.currentTarget.style.border = '1px solid var(--border-color)';
              }}
            >
              <div
                style={{ display: 'flex', alignItems: 'center', gap: '8px', marginBottom: '6px' }}
              >
                <i
                  className={`fas ${icon}`}
                  style={{
                    color: selected ? 'var(--color-primary)' : 'var(--text-muted)',
                    fontSize: '13px',
                    width: '16px',
                  }}
                />
                <span
                  style={{
                    fontWeight: 600,
                    fontSize: '13px',
                    color: selected ? 'var(--color-primary)' : 'var(--color_level1)',
                  }}
                >
                  {key}
                </span>
                {selected && (
                  <i
                    className="fas fa-circle-check ms-auto"
                    style={{ color: 'var(--color-primary)', fontSize: '12px' }}
                  />
                )}
              </div>
              <p style={{ margin: 0, fontSize: '12px', lineHeight: '1.4' }}>{text}</p>

              {selected && !['public'].includes(id) && (
                <button
                  className="btn btn-success btn-sm ms-auto d-flex"
                  data-testid="access-mode-edit"
                  onClick={(e) => {
                    e.stopPropagation();
                    onEdit();
                  }}
                >
                  Edit
                </button>
              )}
            </button>
          );
        })}
      </div>
    </Row>
  );
}

function NewAccessModeSettingsForm(props) {
  return (
    <NgForm
      value={props.value}
      onChange={(settings) => {
        if (settings && JSON.stringify(props.value, null, 2) !== JSON.stringify(settings, null, 2))
          props.onChange(settings);
      }}
      schema={props.schema}
      flow={props.flow}
    />
  );
}

function AccessModeLayout({ children, hide, onConfirm }) {
  return (
    <div className="wizard">
      <div className="wizard-container" style={{ maxWidth: 750 }}>
        <div
          style={{
            flex: 1,
            display: 'flex',
            flexDirection: 'column',
            padding: '2.5rem',
            paddingBottom: '5rem',
          }}
        >
          <label style={{ fontSize: '1.15rem', marginBottom: '2rem' }}>
            <i className="fas fa-times me-3" onClick={hide} style={{ cursor: 'pointer' }} />
            <span>Edit</span>
          </label>
          {children}

          <div
            style={{
              position: 'fixed',
              right: '2rem',
              bottom: 0,
              left: 0,
              zIndex: 1000,
              background: 'var(--bg-color_level1)',
              borderTop: '1px solid var(--border-color)',
            }}
            className="p-3 d-flex justify-content-end"
          >
            <button
              onClick={onConfirm}
              type="btn"
              className="btn btn-success"
              data-testid="access-mode-save"
            >
              Save
            </button>
          </div>
        </div>
      </div>
    </div>
  );
}

function AccessModeConfiguration({ value, hide, onConfirm, accessModeType }) {
  const [accessModeConfiguration, setAccessModeConfiguration] = useState(() => value);

  if (
    ['mtls', 'oauth2-local', 'oauth2-remote', 'jwt', 'public', 'keyless'].includes(accessModeType)
  )
    return (
      <AccessModeConfigurationExceptApikey
        value={value}
        hide={hide}
        accessModeType={accessModeType}
        onConfirm={onConfirm}
      />
    );

  return (
    <AccessModeLayout hide={hide} onConfirm={() => onConfirm(accessModeConfiguration)}>
      <NgForm
        value={accessModeConfiguration}
        schema={ApiKeysConstants.schema}
        flow={[
          'clientNamePattern',
          'description',
          'validUntil',
          'validity',
          'readOnly',
          'allowClientIdOnly',
          'constrainedServicesOnly',
          'restrictions',
          'rotation',
          { type: 'group', name: 'Miscellaneous', fields: ['metadata', 'tags'] },
        ]}
        onChange={setAccessModeConfiguration}
      />
    </AccessModeLayout>
  );
}

function AccessModeConfigurationExceptApikey({ value, hide, onConfirm, accessModeType }) {
  const [accessModeConfiguration, setAccessModeConfiguration] = useState(() => value);

  return (
    <AccessModeLayout onConfirm={() => onConfirm(accessModeConfiguration)} hide={hide}>
      <NewAccessModeSettingsForm
        schema={AccessModePluginConfigurationForm[accessModeType].schema}
        flow={AccessModePluginConfigurationForm[accessModeType].flow}
        value={accessModeConfiguration}
        onChange={setAccessModeConfiguration}
      />
    </AccessModeLayout>
  );
}

function PlanForm({ plan, onChange, flows = [] }) {
  const [openAccessModeModal, setAccessModeModal] = useState(false);

  const isApikeyPlan = plan?.access_mode_configuration_type === 'apikey';

  const schema = useMemo(
    () => ({
      name: { type: 'string', label: 'Name' },
      description: { type: 'string', label: 'Description' },
      status: {
        type: 'dots',
        label: 'Status',
        props: {
          defaultValue: 'staging',
          options: ['staging', 'published', 'deprecated', 'closed'],
        },
      },
      statusDescription: {
        renderer: ({ rootValue }) => {
          const descriptions = {
            staging:
              "This is the initial phase of a plan, where it exists in draft mode. You can configure the plan, but it won't be visible or accessible to users",
            published:
              'When your plan is finalized, you can publish it to allow subscriptions through the APIM Portal. Once published, subscriptions can access the API via the plan. Published plans remain editable.',
            deprecated:
              'Deprecating a plan makes it unavailable on the APIM Portal, preventing new subscriptions. However, existing subscriptions remain unaffected, ensuring no disruption to current API subscriptions',
            closed:
              'Closing a plan terminates all associated subscriptions, and this action is irreversible. API subscriptions previously subscribed to the plan will no longer have access to the API',
          };
          return (
            <div className="row mb-3" style={{ marginTop: '-1rem' }}>
              <label className="col-xs-12 col-sm-2 col-form-label" />
              <div className="col-sm-10" style={{ fontStyle: 'italic' }}>
                {descriptions[rootValue?.status]}
              </div>
            </div>
          );
        },
      },
      access_mode_configuration_type: {
        renderer: (props) => (
          <AccessModeConfigurationTypeSelector
            onChange={(type) => {
              // a plan that becomes an mtls plan asks both lists of patterns to match
              if (type === 'mtls' && props.rootValue?.access_mode_configuration_type !== 'mtls') {
                props.rootOnChange({
                  ...props.rootValue,
                  access_mode_configuration_type: type,
                  access_mode_configuration: {
                    ...(props.rootValue?.access_mode_configuration || {}),
                    dn_match: 'all',
                  },
                });
              } else {
                props.onChange(type);
              }
            }}
            value={props.value}
            onEdit={() => setAccessModeModal(true)}
          />
        ),
      },
      rateLimiting: {
        type: 'form',
        label: 'Rate Limiting & Quotas',
        schema: {
          strategy: {
            renderer: (props) => {
              return <ThrottlingStrategy value={props.value} onChange={props.onChange} />;
            },
          },
          perIp: {
            type: 'bool',
            label: 'Per IP',
          },
          customPattern: {
            type: 'string',
            label: 'Custom group via expression (header, JWT claim)',
          },
        },
        flow: isApikeyPlan ? ['strategy'] : ['strategy', 'perIp', 'customPattern'],
      },
      selection: {
        type: 'any',
        label: 'Selection',
        visible: (value) =>
          ['keyless', 'jwt', 'mtls', 'oauth2-remote'].includes(
            value?.access_mode_configuration_type
          ),
        help: 'JSON path conditions a call has to meet for this plan to apply to it, all of them, as [{"path": "$.token.tier", "value": "gold"}]. They are evaluated against the request ($.request.method, path, domain, ip, headers, query), the claims of the token ($.token, jwt and oauth2-remote plans), the client certificate ($.certificate.subject_dn, issuer_dn, serial_number, mtls plans) and the client id the plan read ($.client_id). A plan whose selection fails identifies no one, and the next plan gets the call. Empty: every call this plan can identify.',
        props: {
          mode: 'jsonOrPlaintext',
          language: 'json',
          useInternalState: true,
          defaultValue: '[]',
          height: 120,
        },
      },
      counter_failure: {
        type: 'form',
        label: 'Quota counter failure',
        schema: {
          mode: {
            type: 'dots',
            label: 'Mode',
            help: 'What happens when the counter of the quotas of this plan cannot be reached: deny answers a retryable 503, allow lets the call through uncounted.',
            props: { defaultValue: 'deny', options: ['deny', 'allow'] },
          },
          timeout: {
            type: 'number',
            label: 'Timeout',
            help: 'A counter that has not answered by then is a failure. Empty: the failure is the one of the client of the counter.',
            props: { suffix: 'ms' },
          },
        },
        flow: ['mode', 'timeout'],
      },
      circuit_breaker_scope: {
        type: 'dots',
        label: 'Circuit breaker scope',
        help: 'Who shares the circuit breaker of the backend: route, every caller of the route, or consumer, each consumer of this plan gets its own, so that one consumer making the backend fail does not open it for the others.',
        props: { defaultValue: 'route', options: ['route', 'consumer'] },
      },
      pricing: {
        type: 'form',
        label: 'Pricing',
        flow: ['enabled', 'name', 'price', 'currency', 'params'],
        schema: {
          enabled: {
            type: 'bool',
            label: 'Enabled',
          },
          name: {
            visible: (props) => props?.enabled,
            type: 'string',
            label: 'Name',
          },
          price: {
            visible: (props) => props?.enabled,
            type: 'number',
            label: 'Price',
          },
          currency: {
            visible: (props) => props?.enabled,
            type: 'select',
            label: 'Currency',
            props: {
              options: CURRENCIES.map(({ code, name, symbol }) => ({
                value: code,
                label: `${name} - ${symbol}`,
              })),
            },
          },
          params: {
            visible: (props) => props?.enabled,
            type: 'code',
            label: 'Extra parameters',
            props: {
              ngOptions: {
                spread: true,
              },
            },
          },
        },
      },
      plugins: {
        type: 'form',
        label: 'Plugins',
        collapsable: true,
        collapsed: true,
        schema: {
          overrides: {
            type: 'bool',
            label: 'Overrides',
            help: 'When enabled, the plugins of this plan replace the ones of the route, except the access validators that already ran. When disabled, they are appended to them.',
          },
          flow_ref: {
            type: 'select',
            label: 'Plugin chain',
            help: 'Reuse one of the plugin chains of this api instead of listing the plugins here. Any plugin added below extends that chain rather than replacing it.',
            props: {
              isClearable: true,
              options: flows.map((f) => ({ value: f.id, label: f.name || f.id })),
            },
          },
          plugins: {
            renderer: (props) => (
              <PluginsChainDrawer
                value={props.value}
                onChange={props.onChange}
                entityId={plan?.id}
              />
            ),
          },
        },
        flow: ['overrides', 'flow_ref', 'plugins'],
      },
      tags: { type: 'array', label: 'Tags' },
      metadata: { type: 'object', label: 'Metadata' },
      validation: {
        type: 'form',
        label: 'Plan validation',
        schema: {
          kind: {
            type: 'dots',
            label: 'Kind',
            props: {
              defaultValue: 'auto',
              options: [
                { value: 'auto', label: 'Auto' },
                { value: 'manual', label: 'Manual' },
                { value: 'webhook', label: 'Webhook' },
                { value: 'workflow', label: 'Workflow' },
                { value: 'wasm', label: 'Wasm' },
                { value: 'custom', label: 'Custom' },
              ],
            },
          },
          config: {
            type: 'json',
            label: 'Validation config.',
            props: {
              defaultValue: '{}',
              height: 100,
            },
          },
        },
        flow: ['kind', 'config'],
      },
      visibility: {
        label: 'Visibility',
        type: 'form',
        schema: {
          kind: {
            label: 'Kind',
            type: 'dots',
            props: {
              defaultValue: 'public',
              options: [
                { value: 'public', label: 'Public' },
                { value: 'semi_public', label: 'Semi Public' },
                { value: 'private', label: 'Private' },
                { value: 'custom', label: 'Custom' },
              ],
            },
          },
          config: {
            type: 'any',
            label: 'Visibility config.',
            props: {
              mode: 'jsonOrPlaintext',
              language: 'json',
              useInternalState: true,
              defaultValue: '{}',
              height: 100,
            },
          },
        },
        flow: ['kind', 'config'],
      },
    }),
    [setAccessModeModal, isApikeyPlan]
  );

  const flow = useMemo(
    () => [
      { type: 'group', name: 'General', collapsable: false, fields: ['name', 'description'] },
      {
        type: 'group',
        name: 'Lifecycle',
        collapsable: false,
        fields: ['status', 'statusDescription'],
      },
      'visibility',
      {
        type: 'group',
        name: 'Access Mode',
        collapsable: false,
        fields: ['access_mode_configuration_type', 'selection'],
      },
      'rateLimiting',
      {
        type: 'group',
        name: 'Enforcement',
        collapsed: true,
        fields: ['counter_failure', 'circuit_breaker_scope'],
      },
      'pricing',
      'validation',
      'plugins',
      { type: 'group', name: 'Metadata', collapsed: true, fields: ['tags', 'metadata'] },
    ],
    [isApikeyPlan, flows]
  );

  console.log(plan);

  return (
    <>
      {openAccessModeModal && (
        <AccessModeConfiguration
          accessModeType={plan.access_mode_configuration_type}
          value={plan.access_mode_configuration}
          onConfirm={(data) => {
            onChange({
              ...plan,
              access_mode_configuration: data,
            });
            setAccessModeModal(undefined);
          }}
          hide={() => setAccessModeModal(undefined)}
        />
      )}
      <NgForm value={plan} schema={schema} flow={flow} onChange={onChange} />
    </>
  );
}

function ImportPlanModal({ hide, draft, api, updateAPI }) {
  const [planId, setPlan] = useState();

  const importPlan = () => {
    const plan = draft.plans?.find((p) => p.id === planId);

    return updateAPI({
      ...api,
      plans: [
        ...(api.plans || []),
        {
          ...plan,
          enabled: false,
          id: `prod-${plan.id}`,
        },
      ],
    }).then(() => window.location.reload());
  };

  return (
    <div className="wizard">
      <div className="wizard-container" style={{ padding: '1.5rem' }}>
        <div className="d-flex" style={{ flexDirection: 'column', padding: '2.5rem', flex: 1 }}>
          <Header title="Import a plan from draft" onClose={hide} />
          <div className="wizard-content">
            <NgSelectRenderer
              value={planId}
              onChange={setPlan}
              ngOptions={{ spread: true }}
              options={draft.plans || []}
              optionsTransformer={(arr) =>
                arr.map((item) => ({
                  value: item.id,
                  label: item.name,
                }))
              }
            />
          </div>
        </div>
        <div className="d-flex mt-auto ms-auto justify-content-between align-items-center">
          <FeedbackButton
            style={{
              backgroundColor: 'var(--color-primary)',
              borderColor: 'var(--color-primary)',
              padding: '12px 48px',
            }}
            disabled={!planId}
            onPress={importPlan}
            onSuccess={hide}
            icon={() => <i className="fas fa-paper-plane" />}
            text="Copy to prod, then edit"
          />
        </div>
      </div>
    </div>
  );
}

export function Plans(props) {
  const params = useParams();
  const history = useHistory();
  const [plan, setPlan] = useState();
  const { item, version, isDraft, draft, updateAPI, api, updateItem } = useDraftOfAPI();

  const [showImportPlanModal, setImportPlanModal] = useState(false);

  useEffect(() => {
    props.setTitle({
      value: 'Plans',
      noThumbtack: true,
      children: <VersionBadge />,
    });
  }, []);

  if (!item) return <SimpleLoader />;

  const plans = item.plans || [];

  const columns = [
    {
      title: 'Name',
      filterId: 'name',
      content: (item) => item.name,
    },
    {
      title: 'Description',
      filterId: 'description',
      content: (item) => item.description,
    },
    {
      title: 'Type',
      notFilterable: true,
      cell: (_, plan) => {
        return plan.access_mode_configuration_type ? (
          <span className="badge custom-badge api-status-started">
            {ACCESS_MODE_LABELS[plan.access_mode_configuration_type] ||
              plan.access_mode_configuration_type}
          </span>
        ) : (
          <span>—</span>
        );
      },
    },
    {
      title: 'Status',
      notFilterable: true,
      cell: (_, plan) => {
        return STATUS_BADGES[plan.status] ? (
          <span className={`badge custom-badge ${STATUS_BADGES[plan.status]?.cls}`}>
            {STATUS_BADGES[plan.status]?.label || plan.status}
          </span>
        ) : null;
      },
    },
    {
      title: 'Subscribe',
      notFilterable: true,
      cell: (_, plan) =>
        item.state === 'deprecated' ? (
          <span style={{ fontStyle: 'italic' }}>API is deprecated</span>
        ) : plan.status !== 'published' ? (
          <span style={{ fontStyle: 'italic' }}>Plan is not published</span>
        ) : (
          <Button
            type="success"
            className="btn-sm"
            onClick={() => setPlan(plan)}
            data-testid="plan-subscribe"
          >
            Subscribe
          </Button>
        ),
    },
  ];

  const deleteItem = (plan) => {
    return updateItem({
      ...item,
      plans: item.plans?.filter((c) => c.id !== plan.id),
    });
  };

  if (plan) return <NewSubscription plan={plan} {...props} />;

  return (
    <>
      {showImportPlanModal && !isDraft && (
        <ImportPlanModal
          draft={draft}
          api={api}
          updateAPI={updateAPI}
          hide={() => setImportPlanModal(false)}
        />
      )}

      <Table
        parentProps={{ params }}
        navigateTo={(plan) =>
          history.push(`/apis/${params.apiId}/plans/${plan.id}/edit?version=${version}`)
        }
        navigateOnEdit={(plan) =>
          history.push(`/apis/${params.apiId}/plans/${plan.id}/edit?version=${version}`)
        }
        selfUrl={`apis/${params.apiId}/plans`}
        defaultTitle="Plans"
        itemName="Plan"
        formSchema={null}
        formFlow={null}
        columns={columns}
        deleteItem={(item) => deleteItem(item)}
        defaultSort="name"
        defaultSortDesc="true"
        fetchItems={() => Promise.resolve(plans)}
        fetchTemplate={() => Promise.resolve({})}
        showActions={true}
        showLink={false}
        extractKey={(item) => item.id}
        rowNavigation={true}
        hideAddItemAction={true}
        itemUrl={(plan) => `/apis/${params.apiId}/plans/${plan.id}/edit?version=${version}`}
        rawEditUrl={true}
        injectTopBar={() => (
          <div className="d-flex">
            <div className="btn-group input-group-btn mx-1">
              <Link className="btn btn-success btn-sm" to={`plans/new?version=${version}`}>
                <i className="fas fa-plus-circle" /> Create new plan
              </Link>
            </div>
            {!isDraft && (
              <div className="btn-group input-group-btn">
                <button
                  type="button"
                  className="btn btn-primary btn-sm"
                  onClick={() => setImportPlanModal(true)}
                >
                  <i className="fas fa-plus-circle" /> Importer un plan
                </button>
              </div>
            )}
          </div>
        )}
      />
    </>
  );
}

export function PlanEditor(props) {
  const params = useParams();
  const history = useHistory();
  const location = useLocation();

  const { item, updateItem, version } = useDraftOfAPI();

  const isNew = !params.planId;
  const [plan, setPlan] = useState(
    isNew
      ? {
          id: v4(),
          name: 'New plan',
          status: 'staging',
          access_mode_configuration_type: 'apikey',
          access_mode_configuration: {
            enabled: true,
          },
          // a plan is rate limited like a classic apikey unless told otherwise, so the legacy
          // strategy with the default quotas is what a new plan starts with
          rateLimiting: {
            strategy: {
              id: 'LegacyThrottlingStrategyConfig',
              quota: {
                window: 10000000,
                daily: 10000000,
                monthly: 10000000,
              },
            },
          },
        }
      : null
  );

  const [impactedSubscriptions, setImpactedSubscriptions] = useState(null);

  useEffect(() => {
    if (!isNew && item && !plan) {
      const found = item.plans?.find((p) => p.id === params.planId);
      if (found) setPlan(found);
    }
  }, [item]);

  useEffect(() => {
    props.setTitle(undefined);
  }, []);

  if (!item || !plan) return <SimpleLoader />;

  const back = () => historyPush(history, location, `/apis/${params.apiId}/plans`);

  const persist = () => {
    const plans = isNew
      ? [...(item.plans || []), plan]
      : item.plans?.map((p) => (p.id === plan.id ? plan : p));

    return updateItem({ ...item, plans }).then(back);
  };

  const save = () => {
    if (isNew) return persist();

    return listImpactedSubscriptions(item.id, plan.id, version)
      .then((r) => r.json())
      .then((subs) => {
        if (subs.length === 0) return persist();
        setImpactedSubscriptions(subs);
      });
  };

  return (
    <div className="page">
      {impactedSubscriptions && (
        <ImpactedSubscriptionsModal
          originalPlan={item.plans?.find((p) => p.id === params.planId)}
          plan={plan}
          subscriptions={impactedSubscriptions}
          onConfirm={persist}
          hide={() => setImpactedSubscriptions(null)}
        />
      )}
      <PageTitle title={isNew ? 'New Plan' : plan.name} {...props} />
      <div className="displayGroupBtn">
        <FeedbackButton
          type="success"
          onPress={save}
          text={
            <div className="d-flex align-items-center">
              {isNew ? 'Create' : 'Save'} <VersionBadge size="xs" />
            </div>
          }
        />
      </div>
      <PlanForm plan={plan} onChange={setPlan} flows={item?.flows ?? []} />
    </div>
  );
}

function ImpactedSubscriptionsModal({ subscriptions, onConfirm, hide, originalPlan, plan }) {
  const deletionInComing = originalPlan?.status !== 'closed' && plan?.status === 'closed';

  useEffect(() => {
    const onKeyDown = (e) => {
      if (e.key === 'Escape') {
        hide();
      }
    };

    document.addEventListener('keydown', onKeyDown);

    return () => {
      document.removeEventListener('keydown', onKeyDown);
    };
  }, [hide]);

  return (
    <div className="wizard">
      <div className="wizard-container" style={{ padding: '1.5rem', maxWidth: 820 }}>
        <div className="d-flex" style={{ flexDirection: 'column', padding: '2.5rem', flex: 1 }}>
          <Header
            title={`${subscriptions.length} subscription${subscriptions.length > 1 ? 's' : ''} will be impacted`}
            onClose={hide}
          />
          <p className="mt-2" style={{ fontStyle: 'italic' }}>
            Saving this plan will affect the following subscriptions. Review them before confirming.
            {deletionInComing && (
              <div className="alert alert-danger mt-3">
                Be careful: this action will permanently remove all subscriptions linked to this
                plan.
              </div>
            )}
          </p>
          <div className="wizard-content mt-0" style={{ maxHeight: '50vh', overflowY: 'auto' }}>
            {subscriptions.map((sub) => (
              <div
                key={sub.id}
                className="p-3 mb-2"
                style={{
                  border: '1px solid var(--border-color)',
                  borderRadius: '0.5rem',
                  background: 'var(--bg-color_level1)',
                }}
              >
                <div className="">
                  <div className="d-flex align-items-center gap-2">
                    <i className="fas fa-key" style={{ color: 'var(--text-muted)' }} />
                    <strong>{sub.name}</strong>
                    <span className="badge bg-secondary">{sub.status}</span>
                    <span className="badge bg-info">{sub.subscription_kind}</span>
                  </div>
                  <code style={{ fontSize: '11px', color: 'var(--text-muted)' }}>{sub.id}</code>
                </div>
                {sub.description && (
                  <div className="mt-1" style={{ fontSize: '12px', color: 'var(--text-muted)' }}>
                    {sub.description}
                  </div>
                )}
                <div className="mt-2 d-flex gap-3" style={{ fontSize: '12px' }}>
                  <span>
                    <strong>Owner:</strong> {sub.owner_ref}
                  </span>
                  <span>
                    <strong>Tokens:</strong> {(sub.token_refs || []).length}
                  </span>
                  {sub.tags?.length > 0 && (
                    <span>
                      <strong>Tags:</strong> {sub.tags.join(', ')}
                    </span>
                  )}
                </div>
              </div>
            ))}
          </div>
        </div>
        <div className="d-flex mt-auto justify-content-between align-items-center gap-2 p-3">
          <button type="button" className="btn btn-secondary" onClick={hide}>
            Cancel
          </button>
          <FeedbackButton
            style={{
              backgroundColor: 'var(--color-primary)',
              borderColor: 'var(--color-primary)',
              padding: '12px 48px',
            }}
            onPress={onConfirm}
            onSuccess={hide}
            icon={() => <i className="fas fa-paper-plane" />}
            text="Confirm and save"
          />
        </div>
      </div>
    </div>
  );
}
