import { TrustedCaRefs } from './TrustedCaRefs';

export default {
  id: 'cp:otoroshi.next.plugins.NgHasClientCertMatchingApikeyValidator',
  config_schema: {
    trusted_ca_refs: TrustedCaRefs,
  },
  config_flow: ['trusted_ca_refs'],
};
