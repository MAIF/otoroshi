import React, { Component, useState } from 'react';
import * as BackOfficeServices from '../services/BackOfficeServices';
import { nextClient } from '../services/BackOfficeServices';
import { Table, SimpleBooleanInput } from '../components/inputs';
//[REMOVE SERVICEDESC] import { ServiceSidebar } from '../components/ServiceSidebar';
import { Restrictions } from '../components/Restrictions';
import { ApikeyApiRefField, ApikeySharedCredentialInfo } from '../components/ApikeyFlowFields';
import { PluginsChainDrawer } from '../components/PluginsChainDrawer';

import DesignerSidebar from './RouteDesigner/Sidebar';
import Loader from '../components/Loader';
import {
  firstLetterUppercase,
  randomAlphaNumeric,
  randomFirstName,
  randomLastName,
  unsecuredCopyToClipboard,
} from '../util';

import { Tooltip as ReactTooltip } from 'react-tooltip';
import { NgForm } from '../components/nginputs';
import InfoCollapse from '../components/InfoCollapse';
import { WizardFrame } from '../components/wizardframe';

const FIELDS_SELECTOR = 'otoroshi-fields-selector';

const CORE_FIELDS = ['enabled', 'clientId', 'clientName', 'stats', 'credentials'];

class ApikeyBearer extends Component {
  state = { bearer: null, cname: 'fas fa-copy' };

  componentDidMount() {
    this.update();
  }

  componentDidUpdate(prevProps, prevState) {
    const prevClientId = prevProps.rawValue.clientId;
    const curClientId = this.props.rawValue.clientId;
    const prevClientSecret = prevProps.rawValue.clientSecret;
    const curClientSecret = this.props.rawValue.clientSecret;
    if (prevClientId !== curClientId || prevClientSecret !== curClientSecret) {
      this.update();
    }
  }

  copy = () => {
    if (this.state.bearer) {
      try {
        navigator.clipboard.writeText(this.state.bearer);
      } catch (e) {
        console.log(e);
      }
      this.setState({ cname: 'fas fa-check' }, () => {
        setTimeout(() => {
          this.setState({ cname: 'fas fa-copy' });
        }, 2000);
      });
    }
  };

  update = () => {
    if (!window.location.pathname.endsWith('/add')) {
      BackOfficeServices.getBearer(
        this.props.rawValue.clientId,
        this.props.rawValue.clientSecret
      ).then((r) => {
        this.setState({ bearer: r.bearer_new });
      });
    }
  };

  toggle = () => {
    this.setState({ show: !this.state.show });
  };

  render() {
    if (!this.state.bearer) {
      return null;
    }
    let fake = String(this.state.bearer);
    let fourth = parseInt(fake.length / 4, 10);
    fake = fake.substring(0, fourth);
    fake = fake + [...Array(fourth * 3)].map(() => '*').join('');
    return (
      <div className="row mb-3">
        <label className="col-sm-2 col-form-label">
          Apikey Bearer{' '}
          <span>
            <i
              className="far fa-question-circle"
              data-tooltip-content="Your apikey as a bearer to pass in the Authorization header"
              data-tooltip-id="apikey-bearer"
            />
            <ReactTooltip id="apikey-bearer" />
          </span>
        </label>
        <div className="col-sm-10">
          <div className="input-group">
            {!this.state.show && (
              <input type="text" className="form-control" disabled value={fake} />
            )}
            {this.state.show && (
              <input type="text" className="form-control" disabled value={this.state.bearer} />
            )}
            {this.state.show && (
              <span
                className="input-group-text"
                style={{
                  cursor: 'pointer',
                  background: 'none',
                  border: '1px solid var(--input-border)',
                }}
                title="hide bearer"
                onClick={this.toggle}
              >
                <i className="fas fa-eye-slash" style={{ color: 'var(--text)' }} />
              </span>
            )}
            {!this.state.show && (
              <span
                className="input-group-text"
                style={{
                  cursor: 'pointer',
                  background: 'none',
                  border: '1px solid var(--input-border)',
                  text: 'var(--text)',
                }}
                title="show bearer"
                onClick={this.toggle}
              >
                <i className="fas fa-eye" style={{ color: 'var(--text)' }} />
              </span>
            )}
            {navigator.clipboard && window.isSecureContext && (
              <span
                className="input-group-text"
                style={{
                  cursor: 'pointer',
                  background: 'none',
                  border: '1px solid var(--input-border)',
                  text: 'var(--text)',
                }}
                title="copy bearer"
                onClick={this.copy}
              >
                <i className={this.state.cname} style={{ color: 'var(--text)' }} />
              </span>
            )}
          </div>
        </div>
      </div>
    );
  }
}

class ApikeySecret extends Component {
  state = { show: false, cname: 'fas fa-copy' };

  copy = () => {
    try {
      navigator.clipboard.writeText(this.props.value);
    } catch (e) {
      console.log(e);
    }
    this.setState({ cname: 'fas fa-check' }, () => {
      setTimeout(() => {
        this.setState({ cname: 'fas fa-copy' });
      }, 2000);
    });
  };

  toggle = () => {
    this.setState({ show: !this.state.show });
  };

  render() {
    let fake = String(this.props.value);
    let fourth = parseInt(fake.length / 4, 10);
    fake = fake.substring(0, fourth);
    fake = fake + [...Array(fourth * 3)].map(() => '*').join('');
    return (
      <div className="row mb-3">
        <label className="col-sm-2 col-form-label">
          Apikey Secret{' '}
          <span>
            <i
              className="far fa-question-circle"
              data-tooltip-content="The secret is a random key used to validate the API key"
              data-tooltip-id="apikey-secret"
            />
            <ReactTooltip id="apikey-secret" />
          </span>
        </label>
        <div className="col-sm-10">
          <div className="input-group">
            {!this.state.show && (
              <input type="text" className="form-control" disabled value={fake} />
            )}
            {this.state.show && (
              <input
                type="text"
                className="form-control"
                value={this.props.value}
                onChange={(e) => this.props.onChange(e.target.value)}
              />
            )}
            {this.state.show && (
              <span
                className="input-group-text"
                style={{
                  cursor: 'pointer',
                  background: 'none',
                  border: '1px solid var(--input-border)',
                }}
                title="hide secret"
                onClick={this.toggle}
              >
                <i className="fas fa-eye-slash" style={{ color: 'var(--text)' }} />
              </span>
            )}
            {!this.state.show && (
              <span
                className="input-group-text"
                style={{
                  cursor: 'pointer',
                  background: 'none',
                  border: '1px solid var(--input-border)',
                }}
                title="show secret"
                onClick={this.toggle}
              >
                <i className="fas fa-eye" style={{ color: 'var(--text)' }} />
              </span>
            )}
            {navigator.clipboard && window.isSecureContext && (
              <span
                className="input-group-text"
                style={{
                  cursor: 'pointer',
                  background: 'none',
                  border: '1px solid var(--input-border)',
                }}
                title="copy secret"
                onClick={this.copy}
              >
                <i className={this.state.cname} style={{ color: 'var(--text)' }} />
              </span>
            )}
          </div>
        </div>
      </div>
    );
  }
}

const Both = ({ label, rawValue }) => (
  <div className="row mb-3">
    <label className="col-sm-2 col-form-label">{label}</label>
    <div className="col-sm-10">
      <input
        onChange={(e) => ''}
        type="text"
        className="form-control"
        value={`${rawValue.clientId}:${rawValue.clientSecret}`}
      />
    </div>
  </div>
);

const CurlCommand = ({ label, rawValue, env }) => (
  <div className="row mb-3">
    <label className="col-sm-2 col-form-label">{label}</label>
    <div className="col-sm-10">
      {env && (
        <input
          onChange={(e) => ''}
          type="text"
          className="form-control"
          value={`curl -X GET -H '${env.clientIdHeader || 'Otoroshi-Client-Id'}: ${
            rawValue.clientId
          }' -H '${env.clientSecretHeader || 'Otoroshi-Client-Secret'}: ${
            rawValue.clientSecret
          }' http://xxxxxx --include`}
        />
      )}
    </div>
  </div>
);

const BasicAuthToken = ({ label, rawValue }) => (
  <div className="row mb-3">
    <label className="col-sm-2 col-form-label">{label}</label>
    <div className="col-sm-10">
      <input
        onChange={(e) => ''}
        type="text"
        className="form-control"
        value={`Authorization: Basic ${window.btoa(
          rawValue.clientId + ':' + rawValue.clientSecret
        )}`}
      />
    </div>
  </div>
);

const CurlCommandWithBasicAuth = ({ label, rawValue, env }) => (
  <div className="row mb-3">
    <label className="col-sm-2 col-form-label">{label}</label>
    <div className="col-sm-10">
      <input
        onChange={(e) => ''}
        type="text"
        className="form-control"
        value={`curl -X GET -H 'Authorization: Basic ${window.btoa(
          rawValue.clientId + ':' + rawValue.clientSecret
        )}' http://xxxxxx --include`}
      />
    </div>
  </div>
);

const ResetSecret = ({ changeValue }) => (
  <div className="row mb-3">
    <label className="col-sm-2 col-form-label" />
    <div className="col-sm-10">
      <button
        type="button"
        className="btn btn-danger btn-sm"
        onClick={(e) => changeValue('clientSecret', 'apks_' + randomAlphaNumeric(64))}
      >
        <i className="fas fa-sync" /> Reset secret
      </button>
    </div>
  </div>
);

class ResetQuotas extends Component {
  resetQuotas = (e) => {
    e.preventDefault();
    BackOfficeServices.resetRemainingApikeyQuotas(this.props.rawValue.clientId).then(() => {
      window.location.reload();
    });
  };

  render() {
    return (
      <div className="row mb-3">
        <label className="col-sm-2 col-form-label" />
        <div className="col-sm-10">
          <button type="button" className="btn btn-danger btn-sm" onClick={this.resetQuotas}>
            <i className="fas fa-sync" /> Reset quotas consumption
          </button>
        </div>
      </div>
    );
  }
}

// class CopyCredentials extends Component {
//   state = {
//     copyIconName: 'fas fa-copy',
//     showModal: false
//   };

//   copy = (value) => {
//     if (window.isSecureContext && navigator.clipboard) {
//       navigator.clipboard.writeText(value);
//     } else {
//       unsecuredCopyToClipboard(value);
//     }
//     this.setState({
//       copyIconName: 'fas fa-check',
//     });

//     setTimeout(() => {
//       this.setState({
//         copyIconName: 'fas fa-copy',
//       });
//     }, 2000);
//   };
//   render() {
//     const props = this.props;

//     return (
//       <div className="row mb-3">
//         <label className="col-sm-2 col-form-label" />
//         <div className="col-sm-10">
//           {this.state.showModal && <BearerModal
//             bearer={this.state.bearer}
//             onClose={() => this.setState({ showModal: false })}
//           />}
//           <input
//             ref={(r) => (this.clipboard = r)}
//             style={{ position: 'fixed', left: 0, top: -250 }}
//             type="text"
//             value={props.rawValue.clientId + ':' + props.rawValue.clientSecret}
//             alt="copy credentials"
//           />
//           <button
//             type="button"
//             className="btn btn-success btn-sm"
//             onClick={() => {
//               // this.copy(props.rawValue.clientId + ':' + props.rawValue.clientSecret);
//               this.setState({ showModal: true })
//             }}
//           >
//             <i className={this.state.copyIconName} /> Copy credentials to clipboard
//           </button>
//         </div>
//       </div>
//     );
//   }
// }

function BearerModal({ bearer, onClose }) {
  const [copied, setCopied] = useState(false);

  const handleCopy = () => {
    if (window.isSecureContext && navigator.clipboard) {
      navigator.clipboard.writeText(bearer);
    } else {
      unsecuredCopyToClipboard(bearer);
    }
    setCopied(true);
    setTimeout(() => setCopied(false), 2000);
  };

  return (
    <WizardFrame
      title="How to use this Bearer token"
      cancel={onClose}
      noOk
      noCancel={false}
      cancelLabel="Close"
      body={() => (
        <div className="d-flex flex-column gap-3 mt-3 pe-3">
          <ol className="mb-0 ps-3" style={{ lineHeight: '2rem', textAlign: 'start' }}>
            <li>
              Copy the <strong>Bearer token</strong> below
            </li>
            <li>
              Add it as an <strong>Authorization</strong> header in your request
            </li>
          </ol>
          <div
            className="p-2 rounded"
            style={{
              textAlign: 'left',
              background: 'var(--bg-color_level3)',
              whiteSpace: 'pre-wrap',
              overflowWrap: 'break-word',
              fontFamily: 'monospace',
            }}
          >
            <span style={{ color: '#888' }}>curl</span>{' '}
            <span style={{ color: '#888' }}>https://your-api-host/...</span>{' '}
            <span style={{ color: '#f9b000' }}>-H</span>{' '}
            <span style={{ color: '#a3e635' }}>"Authorization: Bearer {bearer}"</span>
          </div>
          <div className="d-flex align-items-center gap-2">
            <input
              className="form-control form-control-sm"
              readOnly
              value={bearer}
              style={{ fontFamily: 'monospace', fontSize: 12, width: '100%' }}
            />
            <button
              type="button"
              className={`btn btn-sm ${copied ? 'btn-success' : 'btn-save'}`}
              style={{ minWidth: 40 }}
              onClick={handleCopy}
              title={copied ? 'Copied!' : 'Copy to clipboard'}
            >
              <i className={`fas ${copied ? 'fa-check' : 'fa-copy'}`} />
            </button>
          </div>
          <p className="mb-0" style={{ fontSize: 12, color: '#888' }}>
            <i className="fas fa-info-circle me-1" />
            The header name <code>Authorization</code> may have been changed in the ApiKey extractor
            settings of the Apikeys plugin on the route or API endpoints.
          </p>
        </div>
      )}
    />
  );
}

function CopyFromLineItem({ item, rowDisplay, text }) {
  const [bearers, setBearers] = useState({});
  const [showModal, setShowModal] = useState(false);
  const [loading, setLoading] = useState(false);

  const fetchAndShow = () => {
    if (bearers[item.clientId]) {
      setShowModal(true);
    } else {
      setLoading(true);
      BackOfficeServices.getBearer(item.clientId, item.clientSecret)
        .then((r) => {
          setBearers((prev) => ({ ...prev, [item.clientId]: r.bearer_new }));
          setShowModal(true);
        })
        .finally(() => setLoading(false));
    }
  };

  const component = (
    <>
      <button
        type="button"
        className="btn btn-success btn-sm"
        onClick={fetchAndShow}
        disabled={loading}
      >
        {text ? text : <i className={loading ? 'fas fa-spinner fa-spin' : 'fas fa-key'} />}
      </button>
      {showModal && bearers[item.clientId] && (
        <BearerModal bearer={bearers[item.clientId]} onClose={() => setShowModal(false)} />
      )}
    </>
  );

  if (rowDisplay)
    return (
      <div className="row mb-3">
        <label className="col-xs-12 col-sm-2 col-form-label"></label>
        <div className="col-sm-10">{component}</div>
      </div>
    );

  return component;
}

function LocalTokensBucketStrategyConfig({ value, onChange }) {
  return (
    <NgForm
      value={value}
      onChange={onChange}
      schema={{
        capacity: {
          type: 'number',
          label: 'Bucket capacity',
          props: {
            defaultValue: 300,
          },
        },
        refillRequestIntervalMs: {
          type: 'number',
          label: 'Refill request interval (ms)',
          props: {
            defaultValue: 50,
          },
        },
        refillRequestedTokens: {
          type: 'number',
          label: 'Refill requested tokens',
          props: {
            defaultValue: 50,
          },
        },
        example: {
          renderer: () => {
            const {
              capacity = 300,
              refillRequestIntervalMs = 50,
              refillRequestedTokens = 50,
            } = value || {};
            const refillsPerSecond = 1000 / refillRequestIntervalMs;
            const tokensPerSecond = refillsPerSecond * refillRequestedTokens;
            const timeToFillBucket = capacity / tokensPerSecond;
            return (
              <div className="row mb-3">
                <label className="col-xs-12 col-sm-2 col-form-label">Example</label>
                <div className="col-sm-10">
                  <p className="m-1">
                    With these settings, the bucket refills <b>{refillRequestedTokens}</b> tokens
                    every <b>{refillRequestIntervalMs}ms</b>
                  </p>
                  <p className="m-1">
                    which means <b>{tokensPerSecond.toFixed(2)}</b> requests/second.
                  </p>
                  <p className="m-1">
                    Starting at full capacity, the bucket fills to capacity ({capacity}) in{' '}
                    <b>{timeToFillBucket.toFixed(2)}s</b>.
                  </p>
                </div>
              </div>
            );
          },
        },
        quota: {
          type: 'form',
          collapsable: false,
          label: 'Allowed Quota',
          schema: {
            daily: {
              type: 'number',
              label: 'Daily Request Quota',
              help: 'The maximum number of requests allowed per day. Once this limit is reached, further requests are blocked until the next day.',
            },
            monthly: {
              type: 'number',
              label: 'Monthly Request Quota',
              help: 'The maximum number of requests allowed per month. Once this limit is reached, further requests are blocked until the next month.',
            },
          },
          flow: ['daily', 'monthly'],
        },
      }}
    />
  );
}
function LegacyThrottlingStrategyConfig({ value, onChange }) {
  return (
    <NgForm
      value={value}
      onChange={onChange}
      schema={{
        quota: {
          type: 'form',
          collapsable: false,
          label: 'Allowed Quota',
          schema: {
            window: {
              type: 'number',
              label: 'Request Quota',
              help: 'The maximum number of requests allowed within each fixed window. Once this limit is reached, additional requests will be blocked until the next window.',
            },
            daily: {
              type: 'number',
              label: 'Daily Request Quota',
              help: 'The maximum number of requests allowed per day. Once this limit is reached, further requests are blocked until the next day.',
            },
            monthly: {
              type: 'number',
              label: 'Monthly Request Quota',
              help: 'The maximum number of requests allowed per month. Once this limit is reached, further requests are blocked until the next month.',
            },
          },
          flow: ['window', 'daily', 'monthly'],
        },
      }}
    />
  );
}
function DistributedRedisThrottlingStrategyConfig({ value, onChange }) {
  return (
    <NgForm
      value={value}
      onChange={onChange}
      schema={{
        quota: {
          type: 'form',
          collapsable: false,
          label: 'Allowed Quota',
          schema: {
            window: {
              type: 'number',
              label: 'Request Quota',
              help: 'The maximum number of requests allowed within each fixed window. Once this limit is reached, additional requests will be blocked until the next window.',
            },
            daily: {
              type: 'number',
              label: 'Daily Request Quota',
              help: 'The maximum number of requests allowed per day. Once this limit is reached, further requests are blocked until the next day.',
            },
            monthly: {
              type: 'number',
              label: 'Monthly Request Quota',
              help: 'The maximum number of requests allowed per month. Once this limit is reached, further requests are blocked until the next month.',
            },
          },
          flow: ['window', 'daily', 'monthly'],
        },
      }}
    />
  );
}
function LuaDistributedRedisThrottlingStrategyConfig({ value, onChange }) {
  return (
    <NgForm
      value={value}
      onChange={onChange}
      schema={{
        quota: {
          type: 'form',
          collapsable: false,
          label: 'Allowed Quota',
          schema: {
            window: {
              type: 'number',
              label: 'Request Quota',
              help: 'The maximum number of requests allowed within each fixed window. Once this limit is reached, additional requests will be blocked until the next window.',
            },
            daily: {
              type: 'number',
              label: 'Daily Request Quota',
              help: 'The maximum number of requests allowed per day. Once this limit is reached, further requests are blocked until the next day.',
            },
            monthly: {
              type: 'number',
              label: 'Monthly Request Quota',
              help: 'The maximum number of requests allowed per month. Once this limit is reached, further requests are blocked until the next month.',
            },
          },
          flow: ['window', 'daily', 'monthly'],
        },
      }}
    />
  );
}
function FixedWindowStrategyConfig({ value, onChange }) {
  return (
    <NgForm
      value={value}
      onChange={onChange}
      schema={{
        windowDurationMs: {
          type: 'number',
          label: 'Window Duration (ms)',
          help: 'The time span of each fixed window in milliseconds. Requests are counted within each window, and throttling limits are applied per window.',
        },
        quota: {
          type: 'form',
          collapsable: false,
          label: 'Allowed Quota',
          schema: {
            window: {
              type: 'number',
              label: 'Request Quota',
              help: 'The maximum number of requests allowed within each fixed window. Once this limit is reached, additional requests will be blocked until the next window.',
            },
            daily: {
              type: 'number',
              label: 'Daily Request Quota',
              help: 'The maximum number of requests allowed per day. Once this limit is reached, further requests are blocked until the next day.',
            },
            monthly: {
              type: 'number',
              label: 'Monthly Request Quota',
              help: 'The maximum number of requests allowed per month. Once this limit is reached, further requests are blocked until the next month.',
            },
          },
          flow: ['window', 'daily', 'monthly'],
        },
      }}
    />
  );
}

export function ThrottlingStrategy({ value, onChange }) {
  const strategies = {
    LegacyThrottlingStrategyConfig,
    DistributedRedisThrottlingStrategyConfig,
    LuaDistributedRedisThrottlingStrategyConfig,
    LocalTokensBucketStrategyConfig,
    FixedWindowStrategyConfig,
  };

  const Component = strategies[value?.id];

  return (
    <>
      <div data-testid="throttling-strategy-select">
        <NgForm
          schema={{
            id: {
              type: 'select',
              label: 'Strategy',
              props: {
                isClearable: true,
                defaultValue: 'LegacyThrottlingStrategyConfig',
                options: [
                  { value: 'LocalTokensBucketStrategyConfig', label: 'Local tokens bucket' },
                  { value: 'LegacyThrottlingStrategyConfig', label: 'Legacy throttling strategy' },
                  {
                    value: 'DistributedRedisThrottlingStrategyConfig',
                    label: 'Distributed throttling strategy',
                  },
                  {
                    value: 'LuaDistributedRedisThrottlingStrategyConfig',
                    label: 'Distributed throttling strategy (using Lua scripts)',
                  },
                  { value: 'FixedWindowStrategyConfig', label: 'Fixed window' },
                ],
              },
            },
          }}
          value={value}
          onChange={onChange}
        />
      </div>

      {Component && <Component value={value} onChange={onChange} />}
    </>
  );
}

class DailyRemainingQuotas extends Component {
  state = {
    quotas: null,
  };

  componentDidMount() {
    BackOfficeServices.fetchRemainingApikeyQuotas(this.props.rawValue.clientId).then((quotas) => {
      console.log(quotas);
      this.setState({ quotas });
    });
  }

  render() {
    const quotas = this.state.quotas || {
      authorizedCallsPerWindow: 0,
      throttlingCallsPerWindow: 0,
      remainingCallsPerWindow: 0,
      authorizedCallsPerDay: 0,
      currentCallsPerDay: 0,
      remainingCallsPerDay: 0,
      authorizedCallsPerMonth: 0,
      currentCallsPerMonth: 0,
      remainingCallsPerMonth: 0,
    };
    return [
      <div className="row mb-3">
        <label htmlFor="input-Throttling quota" className="col-xs-12 col-sm-2 col-form-label">
          Consumed daily calls
          <i
            className="far fa-question-circle"
            data-toggle="tooltip"
            data-placement="top"
            title=""
            data-original-title="The number of calls consumed today"
          />
        </label>
        <div className="col-sm-10">
          <div className="input-group">
            <input
              type="number"
              className="form-control"
              id="input-Throttling quota"
              value={quotas.currentCallsPerDay}
            />
            <div className="input-group-text">calls consumed today</div>
          </div>
        </div>
      </div>,
      <div className="row mb-3">
        <label htmlFor="input-Throttling quota" className="col-xs-12 col-sm-2 col-form-label">
          Remaining daily calls
          <i
            className="far fa-question-circle"
            data-toggle="tooltip"
            data-placement="top"
            title=""
            data-original-title="The remaining number of calls for today"
          />
        </label>
        <div className="col-sm-10">
          <div className="input-group">
            <input
              type="number"
              className="form-control"
              id="input-Throttling quota"
              value={quotas.remainingCallsPerDay}
            />
            <div className="input-group-text">calls remaining for today</div>
          </div>
        </div>
      </div>,
      <div className="row mb-3">
        <label htmlFor="input-Throttling quota" className="col-xs-12 col-sm-2 col-form-label">
          Consumed monthly calls
          <i
            className="far fa-question-circle"
            data-toggle="tooltip"
            data-placement="top"
            title=""
            data-original-title="The number of calls consumed this month"
          />
        </label>
        <div className="col-sm-10">
          <div className="input-group">
            <input
              type="number"
              className="form-control"
              id="input-Throttling quota"
              value={quotas.currentCallsPerMonth}
            />
            <div className="input-group-text">calls consumed this month</div>
          </div>
        </div>
      </div>,
      <div className="row mb-3">
        <label htmlFor="input-Throttling quota" className="col-xs-12 col-sm-2 col-form-label">
          Remaining monthly calls
          <i
            className="far fa-question-circle"
            data-toggle="tooltip"
            data-placement="top"
            title=""
            data-original-title="The remaining number of calls for this month"
          />
        </label>
        <div className="col-sm-10">
          <div className="input-group">
            <input
              type="number"
              className="form-control"
              id="input-Throttling quota"
              value={quotas.remainingCallsPerMonth}
            />
            <div className="input-group-text">calls remaining for this month</div>
          </div>
        </div>
      </div>,
    ];
  }
}

function InfoApikeysCollapse() {
  return (
    <InfoCollapse title="What is an API Key?">
      <p>
        An API Key is the <strong>main entity for API management</strong> in Otoroshi. It is a
        unique credential — composed of a <strong>client ID</strong> and a{' '}
        <strong>client secret</strong> — that identifies and authenticates a consumer when calling
        your protected routes and services.
      </p>
      <p>
        API keys give you fine-grained control over who can access what, how often, and under which
        conditions. Here are some examples of what you can achieve with them:
      </p>
      <ul>
        <li>
          <strong>Authenticate consumers</strong> — clients present their credentials via HTTP
          headers, Basic auth, or even client ID only for simpler use cases.
        </li>
        <li>
          <strong>Enforce quotas and rate limiting</strong> — set throttling (calls per second),
          daily, and monthly quotas to control usage and prevent abuse.
        </li>
        <li>
          <strong>Restrict access</strong> — limit which routes or services a key can access,
          restrict by IP address, allowed/forbidden paths, or HTTP methods (e.g. read-only mode).
        </li>
        <li>
          <strong>Manage lifecycle</strong> — enable or disable keys instantly, set expiration
          dates, and rotate secrets automatically with a configurable grace period.
        </li>
        <li>
          <strong>Track and audit usage</strong> — monitor consumption in real time, track remaining
          quotas, and identify which consumer is responsible for each call.
        </li>
        <li>
          <strong>Organize with metadata</strong> — tag and annotate keys with custom metadata for
          easier management across teams and tenants.
        </li>
      </ul>
      <p>Each API key can be scoped to specific routes, services, or groups.</p>
    </InfoCollapse>
  );
}

const ApiKeysConstants = {
  formSchema: (that) => ({
    _loc: {
      type: 'location',
      props: {},
    },
    remainingQuotas: {
      type: DailyRemainingQuotas,
      props: {
        onRoutes: that.props.onRoutes,
        label: '',
      },
    },
    throttlingStrategy: {
      type: ThrottlingStrategy,
      props: {
        label: '',
      },
    },
    copyCredentials: {
      type: (props) => {
        return <CopyFromLineItem item={props?.rawValue} text="Copy credentials" rowDisplay />;
      },
      props: {
        label: '',
      },
    },
    resetSecret: {
      type: ResetSecret,
      props: {
        label: '',
      },
    },
    resetQuotas: {
      type: ResetQuotas,
      props: {
        onRoutes: that.props.onRoutes,
        label: '',
      },
    },
    clientId: {
      type: 'string',
      props: {
        label: 'ApiKey Id',
        placeholder: 'The ApiKey id',
        help: 'The id is a unique random key that will represent this API key',
        disabled: !window.location.pathname?.endsWith('/add'),
      },
    },
    clientSecret: {
      // type: 'string',
      type: ApikeySecret,
      props: {
        label: 'ApiKey Secret',
        placeholder: 'The ApiKey secret',
        help: 'The secret is a random key used to validate the API key',
        suffix: <i className="fas fa-copy" />,
        suffixStyle: { cursor: 'pointer' },
        suffixCb: (s) => navigator.clipboard.writeText(s),
      },
    },
    bearer: {
      type: ApikeyBearer,
      props: { lable: 'Bearer', thatProps: that.props },
    },
    both: { type: Both, props: { label: 'Both' } },
    curlCommand: { type: CurlCommand, props: { label: 'Curl Command', env: that.props.env } },
    basicAuth: { type: BasicAuthToken, props: { label: 'Basic Auth. Header' } },
    curlCommandWithBasicAuth: {
      type: CurlCommandWithBasicAuth,
      props: { label: 'Curl Command with Basic Auth. Header', env: that.props.env },
    },
    apikeyBearer: {
      type: ApikeyBearer,
      props: { label: 'Curl Command with Apikey header as bearer', env: that.props.env },
    },
    clientName: {
      type: 'string',
      props: {
        label: 'ApiKey Name',
        help: 'A name for the API key, used for debug purposes',
        placeholder: `The name of the client (ie. ${randomFirstName()} ${randomLastName()}'s ApiKey)`,
      },
    },
    description: {
      type: 'string',
      props: {
        label: 'ApiKey description',
        help: 'A useful description for this apikey',
        placeholder: `A useful description for this apikey`,
      },
    },
    authorizedEntities: {
      type: 'array',
      props: {
        label: 'Authorized on',
        placeholder: 'The groups/services of the api key',
        help: 'The groups/services linked to this api key',
        valuesFrom: '/bo/api/groups-and-services',
        optionRenderer: (p) => {
          const colors = {
            service: 'bg-success',
            route: 'bg-info',
            group: 'bg-warning',
          };
          return (
            <div style={{ display: 'flex' }}>
              <div style={{ width: 60 }}>
                <span className={`badge ${colors[p.kind] || 'bd-dark'}`}>{p.kind}</span>
              </div>
              <span>{p.label}</span>
            </div>
          );
        },
      },
    },
    enabled: {
      type: 'bool',
      props: {
        label: 'Enabled',
        placeholder: 'The ApiKey is enabled',
        help: 'If the API key is disabled, then any call using this API key will fail',
      },
    },
    validUntil: {
      type: 'datetime',
      props: {
        label: 'Valid until',
        help: 'Auto disable apikey after this date',
      },
    },
    readOnly: {
      type: 'bool',
      props: {
        label: 'Read only',
        placeholder: 'The ApiKey is read only',
        help: 'If the API key is in read only mode, every request done with this api key will only work for GET, HEAD, OPTIONS verbs',
      },
    },
    allowClientIdOnly: {
      type: 'bool',
      props: {
        label: 'Allow pass by clientid only',
        placeholder: 'Allow pass by clientid only',
        help: 'Here you allow client to only pass client id in a specific header in order to grant access to the underlying api',
      },
    },
    constrainedServicesOnly: {
      type: 'bool',
      props: {
        label: 'Constrained services only',
        help: 'This apikey can only be used on services using apikey routing constraints',
      },
    },
    apiRef: {
      type: ApikeyApiRefField,
    },
    sharedCredentialInfo: {
      type: ApikeySharedCredentialInfo,
    },
    'plugins.overrides': {
      type: 'bool',
      props: {
        label: 'Overrides',
        help: 'When enabled, these plugins replace the ones of the route, except the access validators that already ran. When disabled, they are appended to them.',
      },
    },
    'plugins.plugins': {
      type: PluginsChainDrawer,
    },
    metadata: {
      type: 'object',
      props: {
        label: 'Metadata',
        placeholderKey: 'Metadata Name',
        placeholderValue: 'Metadata value',
        help: 'Some useful metadata',
      },
    },
    tags: {
      type: 'array',
      props: {
        label: 'Tags',
        placeholder: 'admin',
        help: 'The tags assigned to this apikey',
      },
    },
    throttlingQuota: {
      type: 'number',
      props: {
        label: 'Throttling quota',
        placeholder: 'Authorized calls per window',
        suffix: 'calls per window',
        help: 'The authorized number of calls per window. See the `otoroshi.throttlingWindow` config. or `OTOROSHI_THROTTLING_WINDOW` environment variable.',
      },
    },
    dailyQuota: {
      type: 'number',
      props: {
        label: 'Daily quota',
        placeholder: 'Authorized calls per day',
        suffix: 'calls per day',
        help: 'The authorized number of calls per day',
      },
    },
    remainingDailyQuota: { type: 'label', props: { label: 'Daily quota' } },
    monthlyQuota: {
      type: 'number',
      props: {
        label: 'Monthly quota',
        placeholder: 'Authorized calls per month',
        suffix: 'calls per month',
        help: 'The authorized number of calls per month',
      },
    },
    remainingMonthlyQuota: { type: 'label', props: { label: 'Monthly quota' } },
    restrictions: { type: Restrictions, props: { path: 'restrictions' } },

    'rotation.enabled': {
      type: 'bool',
      props: {
        label: 'Enabled',
        help: 'Enabled automatic apikey secret rotation',
      },
    },
    'rotation.rotationEvery': {
      type: 'number',
      props: {
        label: 'Rotation every',
        placeholder: 'rotate secrets every',
        suffix: 'hours',
        help: 'rotate secrets every',
      },
    },
    'rotation.gracePeriod': {
      type: 'number',
      props: {
        label: 'Grace period',
        placeholder: 'period when both secrets can be used',
        suffix: 'hours',
        help: 'period when both secrets can be used',
      },
    },
    'rotation.nextSecret': {
      type: 'string',
      props: {
        disabled: true,
        label: 'Next client secret',
      },
    },
  }),
  columns: (that) => [
    {
      title: 'Name',
      filterId: 'clientName',
      content: (item) => item.clientName,
      wrappedCell: (v, item, table) => {
        if (that.state && that.state.env && that.state.env.adminApikeyId === item.clientId) {
          return (
            <span
              title="This apikey controls the API that drives the UI you're currently using. Without it, Otoroshi UI won't be able to work and anything that uses Otoroshi admin API too. You might not want to delete it"
              className="badge bg-danger"
            >
              {item.clientName}
            </span>
          );
        }
        return item.clientName;
      },
    },
    {
      title: 'ApiKey Id',
      filterId: 'clientId',
      content: (item) => item.clientId,
    },
    {
      title: 'Credentials',
      style: { textAlign: 'center', width: 90 },
      notFilterable: true,
      content: (item) => item.clientName,
      cell: (v, item, table) => <CopyFromLineItem item={item} table={table} />,
    },
    {
      title: 'Enabled',
      filterId: 'enabled',
      notFilterable: true,
      content: (item) => item.enabled,
      cell: (v, item, table) => (
        <SimpleBooleanInput
          value={item.enabled}
          onChange={(value) => {
            nextClient
              .forEntityNext(nextClient.ENTITIES.APIKEYS)
              .patch(
                [
                  {
                    op: 'replace',
                    path: '/enabled',
                    value: value,
                  },
                ],
                item.clientId
              )
              .then(() => table.update());
          }}
        />
      ),
    },
    {
      title: 'Stats',
      style: { textAlign: 'center', width: 70 },
      notFilterable: true,
      content: (item) => (
        <button
          type="button"
          className="btn btn-sm btn-success"
          onClick={(e) => {
            if (e && e.preventDefault) {
              e.preventDefault();
              e.stopPropagation();
            }
            if (window.location.pathname.indexOf('/bo/dashboard/routes') === 0) {
              window.location = `/bo/dashboard/lines/prod/services/${that.props.params.routeId}/apikeys/edit/${item.clientId}/stats`;
            } else {
              window.location = `/bo/dashboard/lines/prod/services/${
                that.state.service ? that.state.service.id : '-'
              }/apikeys/edit/${item.clientId}/stats`;
            }
          }}
        >
          <i className="fas fa-chart-bar" />
        </button>
      ),
    },
  ],
  // ApiKey.allowedQuota takes the quotas of the throttling strategy as soon as there is one, and
  // only falls back on throttlingQuota/dailyQuota/monthlyQuota when there is none. showing the
  // legacy fields next to a strategy would let one edit numbers nothing reads.
  formFlow: (apikey) => [
    //'>>>Location',
    '_loc',
    // read only, on a shared credential and on its alias keys
    ...(apikey && (apikey.sharedCredential || (apikey.apiRef || {}).credential)
      ? ['sharedCredentialInfo', '---']
      : []),
    'clientId',
    'clientSecret',
    'bearer',
    'clientName',
    'description',
    'validUntil',
    'copyCredentials',
    'resetSecret',
    '---',
    'enabled',
    'readOnly',
    'allowClientIdOnly',
    'constrainedServicesOnly',
    //'>>>Authorized on',
    '---',
    'authorizedEntities',
    '>>>API',
    'apiRef',
    '>>>Plugins',
    'plugins.overrides',
    'plugins.plugins',
    '>>> Metadata and tags',
    'tags',
    'metadata',
    '>>>Automatic secret rotation',
    'rotation.enabled',
    'rotation.rotationEvery',
    'rotation.gracePeriod',
    'rotation.nextSecret',
    '>>>Restrictions',
    'restrictions',
    '>>>Call examples',
    'curlCommand',
    'basicAuth',
    'curlCommandWithBasicAuth',
    '>>>Throttling strategy',
    'throttlingStrategy',
    ...(apikey && apikey.throttlingStrategy && apikey.throttlingStrategy.id
      ? []
      : ['>>>Legacy Quotas', 'throttlingQuota', 'dailyQuota', 'monthlyQuota']),
    '>>>Quotas consumption',
    'remainingQuotas',
    'resetQuotas',
  ],
};

export class ServiceApiKeysPage extends Component {
  state = {
    service: null,
    env: this.props.env,
    loading: true,
  };

  onRoutes = window.location.pathname.indexOf('/bo/dashboard/routes') === 0;
  onApis = window.location.pathname.indexOf('/bo/dashboard/apis') === 0;

  sidebarContent(name) {
    if (this.onRoutes) {
      return (
        <DesignerSidebar
          route={{ id: this.props.params.routeId, name }}
          setSidebarContent={this.props.setSidebarContent}
        />
      );
    } else if (this.onApis) {
      return null;
    }
    return null;
    //[REMOVE SERVICEDESC] return (
    //[REMOVE SERVICEDESC]   <ServiceSidebar
    //[REMOVE SERVICEDESC]     env={this.state.service.env}
    //[REMOVE SERVICEDESC]     serviceId={this.props.params.serviceId}
    //[REMOVE SERVICEDESC]     name={name}
    //[REMOVE SERVICEDESC]   />
    //[REMOVE SERVICEDESC] );
  }

  componentWillUnmount() {
    if (this.props.setSidebarContent) this.props.setSidebarContent(null);
  }

  componentDidMount() {
    const fu = this.onRoutes
      ? nextClient.forEntityNext(nextClient.ENTITIES.ROUTES).findById(this.props.params.routeId)
      : this.onApis
        ? nextClient.forEntityNext(nextClient.ENTITIES.APIS).findById(this.props.params.apiId)
        : //[REMOVE SERVICEDESC] : nextClient
          //[REMOVE SERVICEDESC]     .forEntityNext(nextClient.ENTITIES.SERVICES)
          //[REMOVE SERVICEDESC]     .findById(this.props.params.serviceId);
          Promise.resolve({});

    fu.then((service) => {
      if (this.onRoutes) this.props.setTitle(this.props.title || `HTTP Routes Apikeys`);
      else if (this.onApis) this.props.setTitle(this.props.title || `APIs Apikeys`);
      else this.props.setTitle(`Service Apikeys`);

      this.setState({ service, loading: false }, () => {
        this.props.setSidebarContent(this.sidebarContent(service.name));
        if (this.table) {
          this.table.readRoute();
          this.table.update();
        }
      });
    }).catch((_) => {
      this.setState({ loading: false });
    });
  }

  fetchAllApiKeys = (paginationState) => {
    return BackOfficeServices.fetchApiKeysForPage(
      this.props.params.serviceId || this.props.params.routeId || this.props.params.apiId
    );
  };

  createItem = (ak) => {
    delete ak.authorizations;
    delete ak.authorizedGroup;
    return BackOfficeServices.createApiKey(
      this.props.params.serviceId,
      this.props.params.routeId,
      this.props.params.apiId,
      ak
    );
  };

  updateItem = (ak) => {
    // return BackOfficeService;
    delete ak.authorizations;
    delete ak.authorizedGroup;
    return BackOfficeServices.updateApiKey(
      this.props.params.serviceId,
      this.props.params.routeId,
      this.props.params.apiId,
      ak
    );
  };

  deleteItem = (ak) => {
    return BackOfficeServices.deleteApiKey(
      this.props.params.serviceId,
      this.props.params.routeId,
      this.props.params.apiId,
      ak
    );
  };

  render() {
    return (
      <Loader loading={this.state.loading}>
        <InfoApikeysCollapse />
        <Table
          parentProps={this.props}
          selfUrl={
            this.onRoutes
              ? // ? `services/${this.props.params.routeId}/apikeys`
                `routes/${this.props.params.routeId}/apikeys`
              : this.onApis
                ? `apis/${this.props.params.apiId}/apikeys`
                : `lines/${this.props.params.lineId}/services/${this.props.params.serviceId}/apikeys`
          }
          defaultTitle={
            this.onRoutes ? 'Route Apikeys' : this.onApis ? 'APIs Apikeys' : 'Service Apikeys'
          }
          defaultValue={() =>
            nextClient
              .forEntityNext(nextClient.ENTITIES.APIKEYS)
              .template()
              .then((apk) => ({
                ...apk,
                clientName: `${randomFirstName()} ${randomLastName()}'s api-key`,
                throttlingStrategy: {
                  "id": "LegacyThrottlingStrategyConfig",
                  "quota": {
                    "window": 1000,
                    "daily": 1000000,
                    "monthly": 1000000
                  }
                },
                authorizedEntities: this.onRoutes
                  ? [
                      `route_${this.props.params.routeId}`, // just authorize the route
                    ]
                  : this.onApis
                    ? [
                        `api_${this.props.params.apiId}`, // just authorize the api
                      ]
                    : [...(this.state.service.groups || []).map((g) => 'group_' + g)], // Here we authorize the group by default, can be dangerous],
              }))
          }
          _defaultValue={() => ({
            clientId: randomAlphaNumeric(16),
            clientSecret: randomAlphaNumeric(64),
            clientName: `${randomFirstName()} ${randomLastName()}'s api-key`,
            description: '',
            enabled: true,
            throttlingQuota: 100,
            dailyQuota: 1000000,
            monthlyQuota: 1000000000000000000,
            authorizedEntities: this.state.service.groups.map((g) => 'group_' + g),
          })}
          itemName="ApiKey"
          defaultSort="clientName"
          defaultSortDesc="true"
          formSchema={ApiKeysConstants.formSchema(this)}
          formFlow={ApiKeysConstants.formFlow}
          columns={ApiKeysConstants.columns(this)}
          fetchItems={this.fetchAllApiKeys}
          updateItem={this.updateItem}
          deleteItem={this.deleteItem}
          createItem={this.createItem}
          stayAfterSave={true}
          injectTable={(table) => (this.table = table)}
          showActions={true}
          displayTrash={(item) =>
            !(this.state.env && this.state.env.adminApikeyId === item.clientId)
          }
          showLink={false}
          rowNavigation={true}
          export={true}
          kubernetesKind="apim.otoroshi.io/ApiKey"
          navigateTo={(item) => {
            if (this.onRoutes) {
              this.props.history.push(
                `/routes/${this.props.params.routeId}/apikeys/edit/${item.clientId}`
              );
            } else if (this.onApis) {
              this.props.history.push(
                `/apis/${this.props.params.apiId}/apikeys/edit/${item.clientId}`
              );
            } else {
              this.props.history.push(
                `/lines/${this.props.params.lineId}/services/${this.props.params.serviceId}/apikeys/edit/${item.clientId}?group=${item.id}`
              );
            }
          }}
          itemUrl={(i) => {
            if (this.onRoutes) {
              return `/bo/dashboard/routes/${this.props.params.routeId}/apikeys/edit/${i.clientId}`;
            } else if (this.onApis) {
              return `/bo/dashboard/apis/${this.props.params.apiId}/apikeys/edit/${i.clientId}`;
            } else {
              return `/bo/dashboard/lines/${this.props.params.lineId}/services/${this.props.params.serviceId}/apikeys/edit/${i.clientId}`;
            }
          }}
          extractKey={(item) => item.clientId}
        />
      </Loader>
    );
  }
}

export class ApiKeysPage extends Component {
  state = {
    service: null,
    env: this.props.env,
    loading: true,
    fields: {
      enabled: true,
      clientId: true,
      clientName: true,
      stats: true,
      credentials: true,
    },
  };

  ref = React.createRef();

  componentDidMount() {
    this.props.setTitle(`Apikeys`);

    this.loadFields();
  }

  loadFields = () => {
    try {
      const values = JSON.parse(localStorage.getItem(FIELDS_SELECTOR || '{}'));

      if (values.apikeys)
        this.setState({
          fields: values.apikeys,
        });
    } catch (e) {
      // console.log(e);
    } finally {
      this.setState({ loading: false });
    }
  };

  saveFields = (fields) => {
    try {
      const values = JSON.parse(localStorage.getItem(FIELDS_SELECTOR) || '{}');

      localStorage.setItem(
        FIELDS_SELECTOR,
        JSON.stringify({
          ...values,
          apikeys: fields,
        })
      );
    } catch (e) {
      // console.log(e);
    }
  };

  onFieldsChange = (fields) => {
    this.setState(
      {
        fields,
      },
      () => {
        this.saveFields(fields);
        if (this.ref.current) {
          this.ref.current.update();
        }
      }
    );
  };

  fetchAllApiKeys = (paginationState) => {
    return nextClient.forEntityNext(nextClient.ENTITIES.APIKEYS).findAllWithPagination({
      ...paginationState,
      fields: [
        ...Object.keys(this.state.fields).map((field) =>
          this.state.fields[field] ? field : undefined
        ),
        'clientSecret',
      ].filter((c) => c),
    });
  };

  fetchTemplate = () => nextClient.forEntityNext(nextClient.ENTITIES.APIKEYS).template();

  createItem = (ak) => {
    delete ak.authorizations;
    delete ak.authorizedGroup;
    // return BackOfficeServices.createStandaloneApiKey(ak);
    return nextClient.forEntityNext(nextClient.ENTITIES.APIKEYS).create(ak);
  };

  updateItem = (ak) => {
    delete ak.authorizations;
    delete ak.authorizedGroup;
    // return BackOfficeServices.updateStandaloneApiKey(ak);
    return nextClient.forEntityNext(nextClient.ENTITIES.APIKEYS).update(ak, 'clientId');
  };

  deleteItem = (ak) => {
    // return BackOfficeServices.deleteStandaloneApiKey(ak);
    return nextClient.forEntityNext(nextClient.ENTITIES.APIKEYS).delete(ak, 'clientId');
  };

  isAnObject = (v) => typeof v === 'object' && v !== null && !Array.isArray(v);

  buildColumn = (field) => {
    return {
      title: firstLetterUppercase(field.split('.').slice(-1)[0]),
      filterId: firstLetterUppercase(field),
      content: (item) => {
        const value = field.split('.').reduce((r, k) => (r ? r[k] : {}), item);
        if (Array.isArray(value)) {
          return (value || []).map((r) => JSON.stringify(r, null, 2)).join(',');
        } else if (this.isAnObject(value)) {
          return Object.entries(value || {})
            .map(([key, value]) => `${key}:${JSON.stringify(value, null, 2)}`)
            .join(' - ');
        } else if (typeof value == 'boolean') {
          return value ? 'Active' : 'Disabled';
        } else {
          return '' + value;
        }
      },
      notSortable: true,
      notFilterable: true,
    };
  };

  render() {
    const { fields } = this.state;

    const lowercaseFields = Object.entries(fields).map(([key, value]) => [
      key.toLowerCase(),
      value,
    ]);

    const columns = [
      ...ApiKeysConstants.columns(this),
      ...Object.keys(this.state.fields)
        .filter((f) => !CORE_FIELDS.includes(f))
        .map(this.buildColumn),
    ].filter((c) => {
      if (!c) return false;

      return lowercaseFields.find(([key, value]) => {
        if (key === c.title?.toLowerCase() || key === c.filterId?.toLowerCase()) return value;
        return false;
      });
    });

    return (
      <Loader loading={this.state.loading}>
        <InfoApikeysCollapse />
        <Table
          ref={this.ref}
          parentProps={this.props}
          selfUrl={`apikeys`}
          defaultTitle="All apikeys"
          defaultSort="clientName"
          defaultSortDesc="true"
          defaultValue={() =>
            nextClient
              .forEntityNext(nextClient.ENTITIES.APIKEYS)
              .template()
              .then((apk) => ({
                ...apk,
                clientName: `${randomFirstName()} ${randomLastName()}'s api-key`,
                throttlingStrategy: {
                  "id": "LegacyThrottlingStrategyConfig",
                  "quota": {
                    "window": 1000,
                    "daily": 1000000,
                    "monthly": 1000000
                  }
                },
                authorizedEntities: [],
              }))
          }
          _defaultValue={() => ({
            clientId: randomAlphaNumeric(16),
            clientSecret: randomAlphaNumeric(64),
            clientName: `${randomFirstName()} ${randomLastName()}'s api-key`,
            description: '',
            enabled: true,
            throttlingQuota: 100,
            dailyQuota: 1000000,
            monthlyQuota: 1000000000000000000,
            authorizedEntities: [],
          })}
          itemName="Apikey"
          formSchema={ApiKeysConstants.formSchema(this)}
          formFlow={ApiKeysConstants.formFlow}
          columns={columns}
          fields={fields}
          coreFields={CORE_FIELDS}
          addField={(fieldPath) => {
            const newFields = {
              ...fields,
              [fieldPath]: true,
            };

            this.setState(
              {
                fields: newFields,
              },
              () => {
                this.onFieldsChange(newFields);
              }
            );
          }}
          removeField={(fieldPath) => {
            const { [fieldPath]: _, ...newFields } = fields;

            this.setState(
              {
                fields: newFields,
              },
              () => {
                this.onFieldsChange(newFields);
              }
            );
          }}
          onToggleField={(column, enabled) => {
            const newFields = {
              ...fields,
              [column]: enabled,
            };
            this.setState(
              {
                fields: newFields,
              },
              () => {
                this.onFieldsChange(newFields);
              }
            );
          }}
          fetchTemplate={this.fetchTemplate}
          fetchItems={this.fetchAllApiKeys}
          updateItem={this.updateItem}
          deleteItem={this.deleteItem}
          createItem={this.createItem}
          stayAfterSave={true}
          showActions={true}
          // displayTrash={(item) => this.state.env && this.state.env.adminApikeyId === item.clientId}
          displayTrash={(item) =>
            !(this.state.env && this.state.env.adminApikeyId === item.clientId)
          }
          showLink={false}
          rowNavigation={true}
          export={true}
          kubernetesKind="apim.otoroshi.io/ApiKey"
          navigateTo={(item) =>
            this.props.history.push({
              pathname: `/apikeys/edit/${item.clientId}`,
              query: { group: item.id, groupName: item.name },
            })
          }
          itemUrl={(i) => `/bo/dashboard/apikeys/edit/${i.clientId}`}
          extractKey={(item) => item.clientId}
        />
      </Loader>
    );
  }
}
