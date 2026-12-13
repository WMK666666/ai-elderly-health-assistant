const { createProxyMiddleware } = require('http-proxy-middleware');

module.exports = function(app) {
  app.use(
    '/api',
    createProxyMiddleware({
        target: process.env.BACKEND_PROXY_TARGET || 'http://localhost:8080',
        changeOrigin: true,
        secure: false,
        logLevel: 'debug',
        pathRewrite: {
            '^/api': '/api'  // 关键：明确保留 /api 前缀
        },
        onProxyReq: (proxyReq, req, res) => {
          // 转发Cookie
          if (req.headers.cookie) {
            proxyReq.setHeader('Cookie', req.headers.cookie);
          }
          // 只在Content-Type为application/json时设置charset
          const contentType = proxyReq.getHeader('Content-Type');
          if (contentType && contentType.includes('application/json')) {
            proxyReq.setHeader('Content-Type', 'application/json;charset=UTF-8');
          }
          // 对于multipart/form-data，不要修改Content-Type，保留boundary参数
        },
        onError: (err, req, res) => {
          console.error('[Proxy Error]', err.message);
        }
    })
  );

  // WebSocket 通知通道（老人端实时通知 /ws/notifications）
  // 开发模式下前端跑在 3000、后端跑在 8080，不同源，必须代理；
  // 生产(Docker)环境由 nginx 的 location /ws/ 承担同样的转发职责。
  app.use(
    '/ws',
    createProxyMiddleware({
        target: process.env.BACKEND_PROXY_TARGET || 'http://localhost:8080',
        ws: true,          // 关键：处理 Upgrade 握手，否则 WebSocket 无法建立
        changeOrigin: true,
        logLevel: 'debug',
        onError: (err, req, res) => {
          console.error('[WS Proxy Error]', err.message);
        }
    })
  );
};
