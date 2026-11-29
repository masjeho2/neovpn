module.exports = {
  apps: [
    {
      name: 'apkneovpn',
      script: 'server.js',
      cwd: __dirname,
      env: { NODE_ENV: 'production', PORT: 1680 },
      watch: false,
      max_memory_restart: '150M',
    },
  ],
};
