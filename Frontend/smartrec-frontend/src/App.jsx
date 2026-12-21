import React from "react";
import { BrowserRouter } from "react-router-dom";
import AppRoutes from "./routes/AppRoutes";
import { AuthProvider } from "./features/auth/AuthProvider.jsx";
import ErrorBoundary from "./components/common/ErrorBoundary.jsx";
import ToastContainer from "./components/common/ToastContainer.jsx";
import SessionExpiryHandler from "./features/auth/SessionExpiryHandler.jsx";
import { ThemeProvider } from "./context/ThemeContext.jsx";

function App() {
  return (
    <ThemeProvider>
      <ErrorBoundary level="app">
        <AuthProvider>
          <BrowserRouter>
            <AppRoutes />
            <SessionExpiryHandler />
            <ToastContainer />
          </BrowserRouter>
        </AuthProvider>
      </ErrorBoundary>
    </ThemeProvider>
  );
}

export default App;
