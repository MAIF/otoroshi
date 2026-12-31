export default {
  id: 'cp:otoroshi.next.plugins.NgDiscoverySelfRegistrationSink',
  config_schema: {
    hosts: {
      type: 'array',
      array: true,
      format: null,
      label: 'Hosts',
    },
    secret: {
      type: 'password',
      label: 'Secret',
      help: "Asked in an 'Authorization: Bearer' header. Without it, anybody that can call these hosts can register a target",
    },
    routes: {
      type: 'array',
      array: true,
      format: null,
      label: 'Route ids',
      help: 'The routes a target can be registered for. When empty, all the ones that use the service discovery target selector',
    },
    target_template: {
      type: 'object',
      lable: 'Target template',
    },
    registration_ttl: {
      type: 'number',
      label: 'Registration TTLS',
    },
  },
  config_flow: ['hosts', 'secret', 'routes', 'target_template', 'registration_ttl'],
};
