import React from "react";
import { BrowserRouter } from "react-router-dom";
import AppRoutes from "./routes/AppRoutes";
import { AuthProvider } from "./features/auth/AuthProvider.jsx";
import ToastContainer from "./components/common/ToastContainer.jsx";
import SessionExpiryHandler from "./features/auth/SessionExpiryHandler.jsx";

function App() {
  return (
    <AuthProvider>
      <BrowserRouter>
        <AppRoutes />
        <SessionExpiryHandler />
        <ToastContainer />
      </BrowserRouter>
    </AuthProvider>
  );
}

export default App;
