import { canaryTargets } from './CanaryMode';

export default {
  id: 'cp:otoroshi.next.plugins.TimeControlledCanaryMode',
  config_schema: {
    root: {
      label: 'root',
      type: 'string',
    },
    targets: canaryTargets,
    start: {
      label: 'Start date',
      type: 'date',
      props: { type: 'datetime' },
    },
    stop: {
      label: 'Stop date',
      type: 'date',
      props: { type: 'datetime' },
    },
    increment_percent: {
      label: 'Step',
      type: 'number',
      props: {
        suffix: '%',
      },
    },
  },
  config_flow: ['start', 'stop', 'increment_percent', 'root', 'targets'],
};
