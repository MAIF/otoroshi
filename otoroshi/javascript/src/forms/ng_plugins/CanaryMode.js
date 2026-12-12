import NgBackend from './NgBackend';

// the canary targets are read like the targets of the route backend, so they use the same fields and the same
// template. The template gives a new target a predicate with a type: an empty predicate fails the read of the whole
// canary config
export const canaryTargets = {
  ...NgBackend.schema.targets,
  flow: NgBackend.schema.targets.props.v2.flow,
  props: {
    template: NgBackend.schema.targets.props.v2.template,
  },
};

export default {
  id: 'cp:otoroshi.next.plugins.CanaryMode',
  config_schema: {
    root: {
      label: 'root',
      type: 'string',
    },
    targets: canaryTargets,
    traffic: {
      label: 'traffic',
      type: 'number',
    },
  },
  config_flow: ['traffic', 'targets', 'root'],
};
