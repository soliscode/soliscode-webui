// verify.sh only: a DOM but NOT panelPackTest(), so the createRoot spy is absent. The kit must fail.
export default { test: { environment: 'jsdom' } };
