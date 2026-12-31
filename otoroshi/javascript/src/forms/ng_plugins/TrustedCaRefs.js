// the authorities whose client certificates a plugin accepts
export const TrustedCaRefs = {
  type: 'array-select',
  label: 'Trusted authorities',
  help: 'The CA certificates of the store that must have signed the client certificate: its chain has to lead to one of them. A revoked or deleted authority refuses every certificate. Empty: the authorities that the organization of the route can read.',
  props: {
    optionsFrom: '/bo/api/proxy/api/certificates',
    optionsTransformer: (certificates) =>
      (certificates || [])
        .filter((certificate) => certificate.ca)
        .map((certificate) => ({ label: certificate.name, value: certificate.id })),
  },
};
