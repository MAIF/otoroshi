#!/usr/bin/env bash

export SBT_OPTS="-Xmx8G -Xss16M"

LOCATION=`pwd`

clean () {
  cd $LOCATION
  rm -rf $LOCATION/otoroshi/target/universal
  rm -rf $LOCATION/manual/target/universal
  rm -rf $LOCATION/docs/manual
}


build_ui () {
  cd $LOCATION/otoroshi/javascript
  npm install
  npm run build
}

build_manual () {
  cd $LOCATION/manual
  sbt ';clean;paradox'
  cp -r $LOCATION/manual/target/paradox/site/main $LOCATION/docs
  mv $LOCATION/docs/main $LOCATION/docs/manual
}

build_server () {
  cd $LOCATION/otoroshi
  sbt ';clean;compile;dist;assembly'
}

compile_server () {
  cd $LOCATION/otoroshi
  sbt ';clean;compile'
}

test_server () {
  cd $LOCATION/otoroshi
  # Browser-tagged tests (playwright-java) are excluded here and run in the
  # dedicated "Server Browser Tests" workflow (server_browser_tests.yaml).
  # ApikeyAuthModuleSpec, OtoBearerAuthSpec and the two ApikeyJwtKid specs are security regression
  # specs that cannot live in PluginsTestSpec: each needs its own otoroshi instance, and
  # ApikeyJwtPinnedKidSpec its own configuration. chained rather than grouped in a Suites so that
  # Test / testGrouping gives each one its own forked jvm.
  # ResponseCompressorSpec and BrotliResponseCompressorSpec cover the gzip and brotli compressors, the
  # browser part of the brotli one runs in test_server_with_browser.
  TEST_STORE=inmemory sbt ';testOnly UnitTests;testOnly OtoroshiTests;testOnly ExpressionLanguageTests;testOnly BackendMtlsTests;testOnly BackendMtlsWsTlsIdentitiesTests;testOnly FrontendTlsTests;testOnly ApiPlanMtlsTests;testOnly functional.Http3Spec;testOnly functional.Http3RequestParitySpec;testOnly functional.ApikeyAuthModuleSpec;testOnly functional.OtoBearerAuthSpec;testOnly functional.OtoroshiInfoTokenSpec;testOnly functional.ForwardedHeaderPluginSpec;testOnly functional.ProxyProtocolServersSpec;testOnly functional.NettyWebsocketsSpec;testOnly functional.IpAddressBlockListChainSpec;testOnly functional.ApiSubscriptionKindSpec;testOnly functional.ApikeyJwtKidSpec;testOnly functional.ApikeyJwtPinnedKidSpec;testOnly functional.OpenApiSchemasSpec;testOnly functional.ResponseCompressorSpec;testOnly functional.BrotliResponseCompressorSpec -- -l Browser;testOnly functional.JqEmptyBodySpec;testOnly functional.PluginsTestSpec -- -l Browser'
  # TEST_STORE=inmemory sbt ';testOnly ExpressionLanguageTests;testOnly BackendMtlsTests;testOnly FrontendTlsTests;testOnly functional.Http3Spec;testOnly OtoroshiTests;test
  # Only functional.PluginsTestSpec -- -l Browser -l Docker'
  rc=$?; if [ $rc != 0 ]; then exit $rc; fi
  # TEST_STORE=redis sbt test
  # rc=$?; if [ $rc != 0 ]; then exit $rc; fi
  # TEST_STORE=cassandra sbt test
  # rc=$?; if [ $rc != 0 ]; then exit $rc; fi
}

test_server_with_browser () {
  cd $LOCATION/otoroshi
  TEST_STORE=inmemory sbt ';testOnly functional.PluginsTestSpec -- -n Browser;testOnly functional.BrotliResponseCompressorSpec -- -n Browser'
  rc=$?; if [ $rc != 0 ]; then exit $rc; fi
}

test_mtls () {
  cd $LOCATION/scripts/tools/mtls-tests
  sh ./test.sh
  rc=$?; if [ $rc != 0 ]; then exit $rc; fi
}

case "${1}" in
  all)
    clean
    build_ui
    rc=$?; if [ $rc != 0 ]; then exit $rc; fi
    # build_manual
    build_server
    rc=$?; if [ $rc != 0 ]; then exit $rc; fi
    test_server
    rc=$?; if [ $rc != 0 ]; then exit $rc; fi
    test_mtls
    rc=$?; if [ $rc != 0 ]; then exit $rc; fi
    ;;
  test_server_with_browser)
    clean
    build_ui
    rc=$?; if [ $rc != 0 ]; then exit $rc; fi
    compile_server
    rc=$?; if [ $rc != 0 ]; then exit $rc; fi
    test_server_with_browser
    rc=$?; if [ $rc != 0 ]; then exit $rc; fi
    ;;
  test_server)
    clean
    compile_server
    rc=$?; if [ $rc != 0 ]; then exit $rc; fi
    test_server
    rc=$?; if [ $rc != 0 ]; then exit $rc; fi
    ;;
  ui)
    build_ui
    ;;
  clean)
    clean
    ;;
  manual)
    manual
    ;;
  server)
    build_server
    ;;
  test_mtls)
    test_mtls
    ;;
  *)
     clean
    build_ui
    build_manual
    build_server
    test_server
    test_mtls
esac

exit ${?}
