import React, { useCallback, useEffect, useRef, useState } from "react";
import { Link, useLocation, useNavigate } from "react-router-dom";
import Button from "../common/Button";
import Input from "../common/Input";
import ErrorMessage from "../common/ErrorMessage";
import { useAuth } from "../../features/auth/AuthProvider.jsx";
import { toast } from "../../store/toastStore.js";
import { sanitizeReturnUrl } from "../../utils/toastPolicy.js";
import { consumeSessionReturnUrl } from "../../utils/sessionExpiryPolicy.js";
import { validateEmailOrPhone, validatePassword } from "../../utils/validators";

const initialValues = {
  emailOrPhone: "",
  password: "",
  remember: true,
};

const GoogleIcon = () => (
  <svg className="google-icon" viewBox="0 0 24 24" aria-hidden="true">
    <path
      fill="#4285F4"
      d="M23.49 12.27c0-.79-.07-1.54-.2-2.27H12v4.29h6.47c-.28 1.5-1.13 2.77-2.4 3.62v3.01h3.89c2.27-2.09 3.53-5.17 3.53-8.65z"
    />
    <path
      fill="#34A853"
      d="M12 24c3.24 0 5.96-1.07 7.95-2.91l-3.89-3.01c-1.08.72-2.46 1.15-4.06 1.15-3.13 0-5.78-2.11-6.73-4.95H1.25v3.1C3.23 21.31 7.3 24 12 24z"
    />
    <path
      fill="#FBBC05"
      d="M5.27 14.28A7.2 7.2 0 0 1 4.89 12c0-.79.14-1.56.38-2.28v-3.1H1.25A11.96 11.96 0 0 0 0 12c0 1.93.46 3.75 1.25 5.38l4.02-3.1z"
    />
    <path
      fill="#EA4335"
      d="M12 4.77c1.76 0 3.34.61 4.58 1.8l3.45-3.45C17.95 1.18 15.23 0 12 0 7.3 0 3.23 2.69 1.25 6.62l4.02 3.1C6.22 6.88 8.87 4.77 12 4.77z"
    />
  </svg>
);

const LoginForm = () => {
  const navigate = useNavigate();
  const location = useLocation();
  const { login, googleLogin } = useAuth();
  const [returnDestination] = useState(() => {
    const stateFrom = location.state?.from;
    if (stateFrom?.pathname) {
      return sanitizeReturnUrl(stateFrom.pathname, stateFrom.search);
    }
    return consumeSessionReturnUrl();
  });
  const [values, setValues] = useState(initialValues);
  const [errors, setErrors] = useState({});
  const [loading, setLoading] = useState(false);
  const [showPassword, setShowPassword] = useState(false);
  const [formError, setFormError] = useState("");
  const [googleLoading, setGoogleLoading] = useState(false);
  const googleBusy = useRef(false);
  const googleReady = useRef(false);
  const googleButtonRef = useRef(null);
  const googleClientId = import.meta.env.VITE_GOOGLE_CLIENT_ID;

  const handleGoogleCredential = useCallback(
    async (credentialResponse) => {
      const credential = credentialResponse?.credential;
      if (!credential || googleBusy.current) {
        if (!credential)
          setFormError(
            "Không nhận được thông tin đăng nhập từ Google. Vui lòng thử lại.",
          );
        return;
      }

      googleBusy.current = true;
      setGoogleLoading(true);
      setFormError("");
      try {
        await googleLogin(credential);
        toast.success({
          title: "Đăng nhập thành công",
          message: "Chào mừng bạn quay trở lại không gian làm việc SmartRec.",
          dedupeKey: "auth:login-success",
        });
        navigate(returnDestination, { replace: true });
      } catch (error) {
        setFormError(
          error.message || "Đăng nhập Google thất bại. Vui lòng thử lại.",
        );
      } finally {
        googleBusy.current = false;
        setGoogleLoading(false);
      }
    },
    [googleLogin, navigate, returnDestination],
  );

  useEffect(() => {
    if (!googleClientId) return undefined;

    let cancelled = false;
    let timeoutId;

    const initialize = () => {
      if (cancelled || googleReady.current) return;

      if (window.google?.accounts?.id) {
        window.google.accounts.id.initialize({
          client_id: googleClientId,
          callback: handleGoogleCredential,
          cancel_on_tap_outside: true,
        });

        googleReady.current = true;

        if (googleButtonRef.current) {
          googleButtonRef.current.innerHTML = "";

          window.google.accounts.id.renderButton(googleButtonRef.current, {
            type: "standard",
            theme: "outline",
            size: "large",
            text: "continue_with",
            shape: "rectangular",
            width: Math.min(
              530,
              Math.floor(
                googleButtonRef.current.getBoundingClientRect().width,
              ) || 530,
            ),
          });
        }

        return;
      }

      timeoutId = window.setTimeout(initialize, 100);
    };

    initialize();

    const failIfUnavailable = window.setTimeout(() => {
      if (!cancelled && !window.google?.accounts?.id) {
        setFormError(
          "Không thể tải dịch vụ đăng nhập Google. Vui lòng thử lại sau.",
        );
      }
    }, 10000);

    return () => {
      cancelled = true;

      // KHÔNG set:
      // googleReady.current = false;

      window.clearTimeout(timeoutId);
      window.clearTimeout(failIfUnavailable);
    };
  }, [googleClientId, handleGoogleCredential]);

  const validate = () => {
    const nextErrors = {
      emailOrPhone: validateEmailOrPhone(values.emailOrPhone),
      password: validatePassword(values.password),
    };
    Object.keys(nextErrors).forEach((key) => {
      if (!nextErrors[key]) {
        delete nextErrors[key];
      }
    });
    setErrors(nextErrors);
    return Object.keys(nextErrors).length === 0;
  };

  const handleChange = (event) => {
    const { name, value, type, checked } = event.target;
    let nextValue = type === "checkbox" ? checked : value;

    if (name === "emailOrPhone" || name === "password") {
      nextValue = typeof nextValue === 'string' ? nextValue.replace(/\s/g, "") : nextValue;
    }

    setValues((current) => ({
      ...current,
      [name]: nextValue,
    }));
    setErrors((current) => ({ ...current, [name]: "" }));
    setFormError("");
  };

  const handleSubmit = async (event) => {
    event.preventDefault();
    if (!validate()) {
      return;
    }

    setLoading(true);
    setFormError("");
    try {
      await login(values.emailOrPhone, values.password);
      toast.success({
        title: "Đăng nhập thành công",
        message: "Chào mừng bạn quay trở lại không gian làm việc SmartRec.",
        dedupeKey: "auth:login-success",
      });
      navigate(returnDestination, { replace: true });
    } catch (error) {
      setFormError(error.message || "Đăng nhập thất bại. Vui lòng thử lại.");
    } finally {
      setLoading(false);
    }
  };

  return (
    <form className="auth-form login-form" onSubmit={handleSubmit} noValidate>
      <ErrorMessage message={formError} />
      {googleClientId && (
        <>
          <div className="google-button-wrap" aria-busy={googleLoading || loading}>
            <div className="google-button-visual" aria-hidden="true">
              <GoogleIcon />
              <span>Continue with Google</span>
            </div>
            <div
              ref={googleButtonRef}
              className="google-gis-button"
              aria-label="Continue with Google"
            />
            {googleLoading && (
              <span className="google-login-loading">Đang xử lý...</span>
            )}
          </div>

          <div className="auth-divider">
            <span>OR</span>
          </div>
        </>
      )}

      <Input
        id="login-email"
        name="emailOrPhone"
        type="text"
        placeholder="Email hoặc số điện thoại"
        value={values.emailOrPhone}
        error={errors.emailOrPhone}
        onChange={handleChange}
        autoComplete="username"
      />

      <Input
        id="login-password"
        name="password"
        type={showPassword ? "text" : "password"}
        placeholder="Mật khẩu"
        value={values.password}
        error={errors.password}
        onChange={handleChange}
        autoComplete="current-password"
        rightElement={
          <button
            type="button"
            className="ghost-icon-button"
            onClick={() => setShowPassword((current) => !current)}
            aria-label={showPassword ? "Ẩn mật khẩu" : "Hiện mật khẩu"}
          >
            {showPassword ? "Ẩn" : "Hiện"}
          </button>
        }
      />

      <div className="login-options">
        <label className="remember-control">
          <input
            type="checkbox"
            name="remember"
            checked={values.remember}
            onChange={handleChange}
          />
          <span>Ghi nhớ thiết bị này</span>
        </label>
        <Link to="/forgot-password">Quên mật khẩu?</Link>
      </div>

      <Button type="submit" loading={loading}>
        Đăng nhập vào Workspace
      </Button>
    </form>
  );
};

export default LoginForm;
