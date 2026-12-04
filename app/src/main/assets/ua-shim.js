// Make WhatsApp Web see a Windows desktop browser everywhere it looks, not only in the
// User-Agent string (navigator.platform, touch points and User-Agent Client Hints).
(function () {
  if (window.__waaiUaShim) return;
  window.__waaiUaShim = true;
  const def = (obj, prop, value) => {
    try { Object.defineProperty(obj, prop, { get: () => value, configurable: true }); } catch (e) {}
  };
  const m = navigator.userAgent.match(/Chrome\/(\d+)\.([\d.]+)/);
  const major = m ? m[1] : '131';
  const full = m ? m[1] + '.' + m[2] : '131.0.0.0';
  def(Navigator.prototype, 'platform', 'Win32');
  def(Navigator.prototype, 'maxTouchPoints', 0);
  const brands = [
    { brand: 'Chromium', version: major },
    { brand: 'Google Chrome', version: major },
    { brand: 'Not?A_Brand', version: '99' },
  ];
  const uaData = {
    brands, mobile: false, platform: 'Windows',
    getHighEntropyValues: async () => ({
      brands, mobile: false, platform: 'Windows', platformVersion: '15.0.0',
      architecture: 'x86', bitness: '64', model: '', uaFullVersion: full, wow64: false,
      fullVersionList: brands.map((b) => ({ brand: b.brand, version: b.brand === 'Not?A_Brand' ? '99.0.0.0' : full })),
    }),
    toJSON() { return { brands, mobile: false, platform: 'Windows' }; },
  };
  def(Navigator.prototype, 'userAgentData', uaData);
})();
