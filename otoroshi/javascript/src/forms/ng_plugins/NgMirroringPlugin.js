export default {
  id: 'cp:otoroshi.next.plugins.NgTrafficMirroring',
  config_schema: {
    to: {
      type: 'string',
      label: 'Target URL',
    },
    headers: {
      label: 'headers',
      type: 'object',
      help: 'Specify headers',
    },
    enabled: {
      type: 'bool',
      label: 'Enabled',
    },
    capture_response: {
      type: 'bool',
      label: 'Capture response',
    },
    generate_events: {
      type: 'bool',
      label: 'Generate mirroring event',
    },
    percentage: {
      type: 'number',
      label: 'Percentage of requests impacted',
    },
    salt: {
      type: 'string',
      label: 'Salt for percentage impact',
    },
    max_concurrent_calls: {
      type: 'number',
      label: 'Max. concurrent calls',
      help: 'The calls to the mirror this route can make at the same time, on one instance. The other requests are not mirrored. 0 for no limit',
    },
    max_body_size: {
      type: 'number',
      label: 'Max. body size',
      suffix: 'bytes',
      help: 'A request with a larger body is not mirrored, and a larger captured response is cut. 0 for no limit',
    },
    timeout: {
      type: 'number',
      label: 'Timeout',
      suffix: 'millis.',
      help: 'The time the mirror has to answer. 0 for the timeout of the backend of the route',
    },
  },
  config_flow: [
    'enabled',
    'capture_response',
    'generate_events',
    'to',
    'headers',
    'percentage',
    'salt',
    'max_concurrent_calls',
    'max_body_size',
    'timeout',
  ],
};
