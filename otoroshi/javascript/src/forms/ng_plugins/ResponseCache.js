export default {
  id: 'cp:otoroshi.next.plugins.NgResponseCache',
  config_schema: {
    ttl: {
      type: 'number',
      label: 'TTL',
    },
    maxSize: {
      type: 'number',
      label: 'Max cache size',
    },
    autoClean: {
      type: 'bool',
      label: 'Auto clean',
    },
    filter: {
      type: 'form',
      collapsable: true,
      label: 'Filters',
      props: {
        showSummary: true,
        ngOptions: {
          spread: true,
        },
      },
      schema: {
        statuses: {
          type: 'array',
          array: true,
          label: 'Statuses',
        },
        methods: {
          type: 'array',
          array: true,
          label: 'Methods',
        },
        paths: {
          type: 'array',
          array: true,
          label: 'Paths',
        },
        notStatuses: {
          type: 'array',
          array: true,
          label: 'Not statuses',
        },
        notMethods: {
          type: 'array',
          array: true,
          label: 'Not methods',
        },
        notPaths: {
          type: 'array',
          array: true,
          label: 'Not paths',
        },
      },
      flow: ['statuses', 'methods', 'paths', 'notStatuses', 'notMethods', 'notPaths'],
    },
    sharedBetweenCallers: {
      type: 'bool',
      label: 'Shared between callers',
      help: 'Also use the cache for the callers with an apikey, a session, a token or a client certificate. Only if the responses do not depend on the caller',
    },
    ignoreCacheControl: {
      type: 'bool',
      label: 'Ignore Cache-Control',
      help: 'Do not follow the Cache-Control and Vary headers of the responses',
    },
  },
  config_flow: ['ttl', 'maxSize', 'autoClean', 'filter', 'sharedBetweenCallers', 'ignoreCacheControl'],
};
