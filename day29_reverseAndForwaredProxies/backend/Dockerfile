# Small official Node.js image (Alpine = ~50 MB).
FROM node:22-alpine

# Application directory inside the image.
WORKDIR /app

# Copy only the server file; there are no npm dependencies.
COPY server.js .

# Document the port the app listens on.
EXPOSE 3000

# Drop root privileges; the official image ships a `node` user.
USER node

# Production mode for any Node libraries that check it.
ENV NODE_ENV=production

# Start the server.
CMD ["node", "server.js"]
