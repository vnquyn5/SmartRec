import React from 'react';
import AuthBrand from './AuthBrand';
import ThemeToggle from '../common/ThemeToggle.jsx';

const AuthCard = ({ children, className = '' }) => {
  return (
    <section className={`auth-card ${className}`}>
      <div className="auth-card-top">
        <AuthBrand compact />
        <ThemeToggle compact />
      </div>
      {children}
    </section>
  );
};

export default AuthCard;
