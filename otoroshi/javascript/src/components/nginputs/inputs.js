import React, { Component, Suspense } from 'react';
import isFunction from 'lodash/isFunction';
import { OffSwitch, OnSwitch } from '../inputs/BooleanInput';
import { Location } from '../Location';
import { ObjectInput } from '../inputs';
import isEqual from 'lodash/isEqual';
import { Forms } from '../../forms';
import { ReactSelectOverride } from '../inputs/ReactSelectOverride';

import { Tooltip as ReactTooltip } from 'react-tooltip';
import { v4 as uuid } from 'uuid';
import MonacoEditor from '@monaco-editor/react';
import { Button } from '../Button';

const CodeInput = React.lazy(() => import('../inputs/CodeInput'));

export const RawMonacoEditor = MonacoEditor;

const isEmptyReadOnlyValue = (value) => {
  if (value === undefined || value === null || value === '') return true;
  if (Array.isArray(value)) return value.length === 0;
  if (typeof value === 'object' && !React.isValidElement(value)) {
    return Object.keys(value).length === 0;
  }
  return false;
};

const ReadOnlyField = ({ value, type, pre }) => {
  if (type === 'bool') {
    const on = value === true || value === 'true' || value === 'Yes';
    return (
      <span className="ng-ro-value">
        <span className={`ng-ro-badge ng-ro-badge--${on ? 'on' : 'off'}`}>
          <span className="ng-ro-dot" />
          {on ? 'Yes' : 'No'}
        </span>
      </span>
    );
  }

  if (pre || type === 'code') {
    if (isEmptyReadOnlyValue(value)) {
      return (
        <span className="ng-ro-value">
          <span className="ng-ro-empty">Not set</span>
        </span>
      );
    }
    const text = typeof value === 'string' ? value : JSON.stringify(value, null, 2);
    return <pre className="ng-ro-code">{text}</pre>;
  }

  if (isEmptyReadOnlyValue(value)) {
    return (
      <span className="ng-ro-value">
        <span className="ng-ro-empty">Not set</span>
      </span>
    );
  }

  if (React.isValidElement(value)) {
    return <span className="ng-ro-value">{value}</span>;
  }

  if (Array.isArray(value)) {
    if (value.some(React.isValidElement)) {
      return <span className="ng-ro-value">{value}</span>;
    }
    return (
      <span className="ng-ro-value">
        {value.map((v, i) => (
          <span className="ng-ro-chip" key={i}>
            {typeof v === 'object' && v !== null ? JSON.stringify(v) : String(v)}
          </span>
        ))}
      </span>
    );
  }

  if (type === 'object' || (typeof value === 'object' && value !== null)) {
    return (
      <span className="ng-ro-kv">
        {Object.entries(value).map(([k, v]) => (
          <span className="ng-ro-kv-row" key={k}>
            <span className="ng-ro-kv-key">{k}</span>
            <span className="ng-ro-kv-val">
              {typeof v === 'object' && v !== null ? JSON.stringify(v) : String(v)}
            </span>
          </span>
        ))}
      </span>
    );
  }

  return <span className="ng-ro-value">{String(value)}</span>;
};

export class NgLocationRenderer extends Component {
  render() {
    const schema = this.props.schema;
    const props = schema.props || {};
    const readOnly = this.props.readOnly;
    const FormRenderer = this.props.components.FormRenderer;

    const component = (
      <Location
        {...props}
        readOnly={readOnly}
        tenant={this.props.value?.tenant || 'default'}
        teams={this.props.value?.teams || ['default']}
        onChangeTenant={(tenant) =>
          this.props.onChange({
            ...this.props.value,
            tenant,
          })
        }
        onChangeTeams={(teams) =>
          this.props.onChange({
            ...this.props.value,
            teams,
          })
        }
      />
    );

    if (readOnly) {
      return component;
    } else {
      return (
        <FormRenderer
          embedded={true}
          breadcrumb={[]} // TODO
          setBreadcrumb={this.props.setBreadcrumb} // TODO
          rawSchema={{
            label: 'Location',
            collapsable: props.collapsed !== undefined ? props.collapsable : true,
            collapsed: props.collapsed !== undefined ? props.collapsed : true,
          }}
        >
          {component}
        </FormRenderer>
      );
    }
  }
}

export class NgDotsRenderer extends Component {
  isAnObject = (v) => typeof v === 'object' && v !== null && !Array.isArray(v);

  render() {
    const schema = this.props.schema || {};
    const props = schema.props || this.props || {};
    const readOnly = this.props.readOnly;

    const options = props.options || this.props.options;

    const isValueArray = Array.isArray(this.props.value);

    const onClick = (selectedValue) => {
      const value = this.props.value || props.defaultValue;

      if (isValueArray) {
        if (value.includes(selectedValue)) return value.filter((opt) => opt !== selectedValue);
        else return [...value, selectedValue];
      } else {
        return selectedValue;
      }
    };

    const value = this.props.value || props.defaultValue;
    const schemaProps = this.props.rawSchema?.props;

    return (
      <LabelAndInput {...this.props}>
        <div
          className="d-flex flex-wrap align-items-center"
          style={{ height: '100%', gap: '.25em' }}
        >
          {readOnly && <ReadOnlyField value={value} />}
          {!readOnly &&
            options.map((option) => {
              const optObj = this.isAnObject(option);
              const rawOption = optObj ? option.value : option;
              const selected = isValueArray ? value.includes(rawOption) : value === rawOption;

              let backgroundColorFromOption = null;
              let opacityFromOption = 1;
              // let btnBackground = '';

              if (option.color) backgroundColorFromOption = `${option.color}`;
              opacityFromOption = `${selected ? 1 : 0.75}`;

              let style = {
                borderRadius: '24px',
                backgroundColor: backgroundColorFromOption,
                opacity: opacityFromOption,
              };

              if (backgroundColorFromOption) {
                style = {
                  ...style,
                  color: '#fff',
                };
              }

              return (
                <button
                  className={`btn btn-radius-25 btn-sm ${
                    backgroundColorFromOption ? '' : selected ? 'btn-success' : 'btn-dark'
                  } me-1 px-3 mb-1`}
                  type="button"
                  key={rawOption}
                  style={style}
                  onClick={() => {
                    const newOption = onClick(rawOption);

                    if (schemaProps?.resetOnChange) {
                      this.props.rootOnChange({
                        [this.props.name]: newOption,
                      });
                    } else {
                      this.props.onChange(newOption);
                    }
                  }}
                >
                  {selected && <i className="fas fa-check me-1" />}
                  {optObj ? option.label || option.value : option}
                </button>
              );
            })}
        </div>
      </LabelAndInput>
    );
  }
}

export class NgCustomFormsRenderer extends Component {
  state = {
    showComponent: false,
    propsFromParent: {},
  };

  hideComponent = () => {
    this.setState({
      showComponent: false,
    });
  };

  render() {
    const { showComponent, propsFromParent } = this.state;
    const schema = this.props.rawSchema;
    const props = schema?.props || {};

    const Component = Forms[schema.type];

    const LauncherComponent = React.createElement(props.componentLauncher, {
      value: this.props.value,
      onChange: this.props.onChange,
      ...(propsFromParent || {}),
      ...(props.componentsProps || {}),
      openComponent: (propsFromParent) => {
        this.setState({
          showComponent: true,
          propsFromParent: {
            ...(propsFromParent || {}),
            ...(props.componentsProps || {}),
          },
        });
      },
    });

    return (
      <>
        {!showComponent && LauncherComponent}
        {showComponent && (
          <Component
            onChange={this.props.onChange}
            onConfirm={(value) => {
              this.props.onChange(value);
              this.hideComponent();
            }}
            value={this.props.value}
            hide={this.hideComponent}
            {...(propsFromParent || {})}
          />
        )}
      </>
    );
  }
}

export class SingleLineCode extends Component {
  render() {
    return <div>SingleLineCode</div>;
  }
}

export function LabelAndInput(_props) {
  const schema = _props.schema || {};
  const props = schema.props || {};
  const label = _props.label || props.label || _props.rawSchema?.label || _props.name || '...';
  const help = _props.help || props.help || _props.rawSchema?.help || _props.help;
  const ngOptions = _props.ngOptions || props.ngOptions || _props.rawSchema?.props?.ngOptions || {};
  const labelColumn = _props.labelColumn || props.labelColumn || 2;

  if ((ngOptions.spread && !_props.readOnly) || _props.raw) {
    return _props.children;
  }

  const margin =
    _props.margin !== undefined
      ? _props.margin
      : props.margin !== undefined
        ? props.margin
        : _props.rawSchema?.props?.margin !== undefined
          ? _props.rawSchema?.props?.margin
          : _props.readOnly
            ? 'mb-0'
            : 'mb-3';

  const style = _props.style || props.style || _props.rawSchema?.props?.margin || {};

  const helpId = uuid();

  return (
    <div className={`row ${margin} ${_props.readOnly ? 'ng-ro-line' : ''}`} style={style}>
      <label
        className={`col-xs-12 col-sm-${labelColumn} col-form-label ${
          _props.readOnly ? 'ng-ro-label' : ''
        }`}
        style={{
          textAlign: labelColumn === 2 ? 'right' : 'left',
        }}
      >
        {label.replace(/_/g, ' ')}{' '}
        {help && (
          <span>
            <i
              className="far fa-question-circle"
              data-tooltip-id={helpId}
              data-tooltip-content={help}
            />
            <ReactTooltip id={helpId} />
          </span>
        )}
      </label>
      <div className={`col-sm-${12 - labelColumn}`}>{_props.children}</div>
    </div>
  );
}

export class NgSingleCodeLineRenderer extends Component {
  render() {
    return (
      <LabelAndInput {...this.props}>
        <SingleLineCode value={this.props.value} onChange={(e) => this.props.onChange(e)} />
      </LabelAndInput>
    );
  }
}

export class NgCodeRenderer extends Component {
  render() {
    const schema = this.props.schema || {};
    const props = schema.props || {};
    const readOnly = this.props.readOnly;

    const { defaultValue } = props;

    return (
      <LabelAndInput {...this.props}>
        {readOnly ? (
          <ReadOnlyField value={this.props.value || defaultValue || '{}'} pre={true} />
        ) : (
          <Suspense fallback={<div>Loading</div>}>
            <CodeInput
              {...this.props.rawSchema?.props}
              value={this.props.value}
              onChange={(e) => this.props.onChange(e)}
              style={{ width: '100%' }}
            />
          </Suspense>
        )}
      </LabelAndInput>
    );
  }
}

export class NgAnyRenderer extends Component {
  constructor(props) {
    super(props);
    this.state = {
      value: this.props.value || this.props.defaultValue || this.props.schema?.props.defaultValue,
    };
  }

  render() {
    const schema = this.props.schema || {};
    const props = schema.props || this.props || {};

    const options = {
      automaticLayout: true,
      selectOnLineNumbers: true,
      minimap: { enabled: false },
      lineNumbers: 'off',
      glyphMargin: false,
      folding: true,
      lineDecorationsWidth: 0,
      lineNumbersMinChars: 0,
      scrollbar: {
        alwaysConsumeMouseWheel: false,
      },
      ...(this.props.options || {}),
      ...(props.config || {}),
    };

    let code = props.useInternalState ? this.state.value : this.props.value;

    if (typeof code === 'object' && code !== null) {
      code = JSON.stringify(code, null, 2);
    }

    if (!!!code) {
      code = '';
    }

    if (code === 'null') {
      code = '';
    }

    if (!isNaN(code)) code = code + '';

    const createEditor = (isFullscreen) => {
      return (
        <MonacoEditor
          height={isFullscreen ? '100%' : props.height}
          width="100%"
          theme="vs-dark"
          language={props.language || 'plaintext'}
          defaultLanguage={props.language || 'plaintext'}
          value={code}
          options={options}
          onChange={(newValue) => {
            if (props.useInternalState) this.setState({ value: newValue });

            if (props.mode === 'jsonOrPlaintext') {
              try {
                this.props.onChange(JSON.parse(newValue));
              } catch (err) {
                this.props.onChange(newValue);
              }
            } else this.props.onChange(newValue);
          }}
        />
      );
    };

    const editor = createEditor(false);

    return (
      <LabelAndInput {...this.props}>
        <div
          style={{
            display: 'flex',
            flex: 1,
            height: '100%',
            position: 'relative',
          }}
        >
          <Button
            type="quiet"
            className="d-flex items-center justify-content-center"
            style={{
              position: 'absolute',
              top: '.25rem',
              right: '.5rem',
              zIndex: 1000,
              width: 24,
              height: 24,
            }}
            onClick={() => {
              window.wizard('Configuration', (ok, cancel) => createEditor(true), {
                additionalClass: 'modal-xl',
                style: { width: '100%' },
                noCancel: true,
                okLabel: 'close',
              });
            }}
          >
            <i className="fas fa-expand" />
          </Button>
          {editor}
        </div>
      </LabelAndInput>
    );
  }
}

export class NgJsonRenderer extends Component {
  render() {
    return (
      <Suspense fallback={<div>Loading</div>}>
        <CodeInput
          {...this.props.rawSchema?.props}
          value={JSON.stringify(this.props.value, null, 2)}
          onChange={(e) => {
            try {
              this.props.onChange(JSON.parse(e));
            } catch (ex) {
              if (e === '') this.props.onChange(e);
              // if (e.length === 0)
              //   this.props.onChange({});
            }
          }}
          style={{ width: '100%', ...(this.props.style || {}) }}
        />
      </Suspense>
    );
  }
}

export class NgStringRenderer extends Component {
  state = {
    touched: false,
  };

  render() {
    const schema = this.props.schema;
    const props = schema?.props || {};
    const readOnly = this.props.readOnly;

    // avoid to have both value and defaultValue props
    const { defaultValue, ...inputProps } = props;

    const { className, suffix, suffixCb, suffixStyle, ...rest } = inputProps;

    const input = (
      <input
        type="text"
        className={`form-control ${className || ''}`}
        placeholder={props.placeholder}
        title={props.help}
        autoFocus={props.autoFocus}
        value={this.state.touched ? this.props.value || '' : this.props.value || defaultValue || ''}
        onChange={(e) => {
          this.props.onChange(e.target.value);

          if (!this.state.touched) this.setState({ touched: true });
        }}
        {...rest}
      />
    );

    return (
      <LabelAndInput {...this.props}>
        {readOnly ? (
          <ReadOnlyField value={this.props.value ?? defaultValue} />
        ) : (
          <>
            {suffix ? (
              <div style={{ display: 'flex' }}>
                {input}
                <span
                  className="input-group-text"
                  onClick={suffixCb ? () => suffixCb(this.props.value) : undefined}
                  style={suffixStyle || {}}
                >
                  {suffix}
                </span>
              </div>
            ) : (
              input
            )}
            {props.subTitle && <span style={{ fontStyle: 'italic' }}>{props.subTitle}</span>}
          </>
        )}
      </LabelAndInput>
    );
  }
}

export class NgPasswordRenderer extends Component {
  render() {
    const schema = this.props.schema;
    const props = schema.props || {};
    return (
      <LabelAndInput {...this.props}>
        <input
          type="password"
          className="form-control"
          placeholder={props.placeholder}
          title={props.help}
          value={this.props.value}
          onChange={(e) => this.props.onChange(e.target.value)}
          {...props}
        />
      </LabelAndInput>
    );
  }
}

export class NgNumberRenderer extends Component {
  state = {
    touched: false,
  };
  render() {
    const schema = this.props.schema;
    const props = schema.props || {};
    const readOnly = this.props.readOnly;

    // avoid to have both value and defaultValue props
    const { defaultValue, unit, ...inputProps } = props;

    const initialValue = this.state.touched
      ? this.props.value
      : this.props.value !== undefined && this.props.value !== null
        ? this.props.value
        : defaultValue;

    return (
      <LabelAndInput {...this.props}>
        {readOnly && <ReadOnlyField value={initialValue} />}
        <div style={{ ...(props.style || {}) }}>
          <div
            style={{
              position: unit ? 'relative' : 'initial',
              display: unit || props.suffix ? 'flex' : 'initial',
            }}
          >
            {!readOnly && (
              <input
                type="number"
                className="form-control"
                placeholder={props.placeholder}
                title={props.help}
                defaultValue={initialValue}
                onChange={(e) => {
                  if (('' + e.target.value).length === 0) {
                    this.props.onChange(0);
                    return;
                  }
                  this.props.onChange(~~e.target.value);
                  if (!this.state.touched) this.setState({ touched: true });
                }}
                {...inputProps}
              />
            )}
            {unit && (
              <div
                style={{
                  position: 'absolute',
                  right: 36,
                  alignSelf: 'center',
                }}
              >
                {unit}
              </div>
            )}
            {props.suffix && (
              <span
                className="input-group-text"
                onClick={props.suffixCb ? () => props.suffixCb(props.value) : undefined}
                style={props.suffixStyle || {}}
              >
                {props.suffix}
              </span>
            )}
          </div>
          {props.subTitle && <span style={{ fontStyle: 'italic' }}>{props.subTitle}</span>}
        </div>
      </LabelAndInput>
    );
  }
}

export class NgHiddenRenderer extends Component {
  render() {
    const schema = this.props.schema;
    const props = schema.props || {};
    return (
      <input
        type="hidden"
        className="form-control"
        placeholder={props.placeholder}
        title={props.help}
        value={this.props.value}
        onChange={(e) => this.props.onChange(e.target.value)}
        {...props}
      />
    );
  }
}

export class NgTextRenderer extends Component {
  render() {
    const schema = this.props.schema;
    const props = schema.props || {};
    return (
      <LabelAndInput {...this.props}>
        <textarea
          placeholder={props.placeholder}
          className="form-control"
          title={props.help}
          onChange={(e) => this.props.onChange(e.target.value)}
          {...props}
        >
          {this.props.value}
        </textarea>
      </LabelAndInput>
    );
  }
}

export class NgDateRenderer extends Component {
  render() {
    const schema = this.props.schema;
    const props = schema.props || {};
    return (
      <LabelAndInput {...this.props}>
        <input
          type={this.props.type || 'date'}
          className="form-control"
          placeholder={props.placeholder}
          title={props.help}
          value={this.props.value}
          onChange={(e) => this.props.onChange(e.target.value)}
          {...props}
        />
      </LabelAndInput>
    );
  }
}

export class NgBooleanRenderer extends Component {
  toggleOff = (e) => {
    if (e && e.preventDefault) e.preventDefault();
    if (!this.props.disabled) this.props.onChange(false);
  };

  toggleOn = (e) => {
    if (e && e.preventDefault) e.preventDefault();
    if (!this.props.disabled) this.props.onChange(true);
  };

  render() {
    const schema = this.props.schema || {};
    const props = schema.props || {};
    const readOnly = this.props.readOnly;

    const value =
      this.props.value === null || this.props.value === undefined
        ? props.defaultValue
        : this.props.value;

    return (
      <LabelAndInput {...this.props}>
        {readOnly ? (
          <ReadOnlyField type="bool" value={value} />
        ) : (
          <>
            {value && <OnSwitch onChange={this.toggleOff} />}
            {!value && <OffSwitch onChange={this.toggleOn} />}
          </>
        )}
      </LabelAndInput>
    );
  }
}

export class NgBoxBooleanRenderer extends Component {
  toggleOff = (e) => {
    if (e && e.preventDefault) e.preventDefault();
    if (!this.props.disabled) this.props.onChange(false);
  };

  toggleOn = (e) => {
    if (e && e.preventDefault) e.preventDefault();
    if (!this.props.disabled) this.props.onChange(true);
  };

  render() {
    const schema = this.props.schema || {};
    const props = schema.props || {};
    const readOnly = this.props.readOnly;

    const value =
      this.props.value === null || this.props.value === undefined
        ? props.defaultValue
        : this.props.value;
    const label =
      this.props.label || props.label || this.props.rawSchema?.label || this.props.name || '...';
    const description =
      this.props.description || props.description || this.props.rawSchema?.description || '...';

    const margin =
      this.props.margin !== undefined
        ? this.props.margin
        : props.margin !== undefined
          ? props.margin
          : this.props.rawSchema?.margin !== undefined
            ? this.props.rawSchema?.margin
            : 3;

    const className = this.props.className;

    const Container = this.props.rawDisplay
      ? ({ children }) => children
      : ({ children }) => (
          <div className={`row mb-${margin} ${className || ''}`}>
            <label className="col-xs-12 col-sm-2 col-form-label" style={{ textAlign: 'right' }}>
              {label}
            </label>
            <div className="col-sm-10">{children}</div>
          </div>
        );

    return (
      <Container>
        <div
          onClick={() => {
            if (!this.props.disabled) this.props.onChange(!value);
          }}
          className="d-flex"
          style={{
            border: 'var(--border-color) solid 1px',
            padding: '5px',
            margin: '5px 0px',
            width: this.props.width || '100%',
            height: '100%',
            borderRadius: '4px',
          }}
        >
          <div className="d-flex justify-content-between flex-column" style={{ flex: 1 }}>
            <div className="me-1" style={{ margin: '10px 0 10px 5px' }}>
              <p>{description}</p>
              {readOnly ? (
                <ReadOnlyField type="bool" value={value} />
              ) : (
                <div className="d-flex align-items-center">
                  {value && <OnSwitch onChange={this.toggleOff} style={{ margin: 0 }} />}
                  {!value && <OffSwitch onChange={this.toggleOn} style={{ margin: 0 }} />}
                  <p className="m-0 ms-2">{value ? 'On' : 'Off'}</p>
                </div>
              )}
            </div>
          </div>
        </div>
      </Container>
    );
  }
}

export class NgArrayRenderer extends Component {
  canShowActions(path) {
    const props = this.props.rawSchema.props || {};

    if (props.disableActions) return false;

    const breadcrumbAsArray = this.props.breadcrumb || [];
    const pathAsArray = path || this.props.path || [];

    if (this.props.breadcrumb === undefined) return true;

    if (path) return isEqual(pathAsArray, breadcrumbAsArray);

    return (
      pathAsArray.length >= breadcrumbAsArray.length &&
      (pathAsArray.join('-').startsWith(pathAsArray.join('-')) ||
        pathAsArray.join('-').startsWith(pathAsArray.join('-')))
    );
  }

  isAnObject = (v) => typeof v === 'object' && v !== null && !Array.isArray(v);

  defaultValues = (current, idx) => {
    const values = {
      number: () => 0,
      boolean: () => false,
      bool: () => false,
      array: () => [],
      string: () => '',
      select: () =>
        current && current.props && current.props.options
          ? current && current.props && current.props.options[0]
          : '',
      form: () => ({
        ...this.generateDefaultValue(current.schema),
      }),
      object: () => {},
      json: () => {},
    };

    if (values[idx]) return values[idx]();

    return undefined;
  };

  generateDefaultValue = (obj) => {
    if (obj?.type) return this.defaultValues(obj, obj.type);

    return Object.entries(obj).reduce((acc, current) => {
      const type = current[1] ? current[1].type : undefined;
      const value = this.defaultValues(current[1], type);
      return {
        ...acc,
        [current[0]]: value ? (typeof value === 'function' ? value() : value) : '',
      };
    }, {});
  };

  render() {
    const schema = this.props.schema;
    const props = schema.props || {};
    const readOnly = this.props.readOnly;
    const ItemRenderer = schema.itemRenderer || this.props.rawSchema.itemRenderer;

    const showActions = this.canShowActions();

    if (readOnly && Array.isArray(this.props.value) && this.props.value.length === 0) {
      return null;
    }

    const customTemplate =
      this.props.rawSchema?.props?.v2?.template ||
      this.props.rawSchema?.props?.template ||
      this.generateDefaultValue(schema);

    const canDeleteFirstItem = this.props.rawSchema?.props?.shouldKeepFirstItem !== true;

    return (
      <LabelAndInput {...this.props}>
        <div
          style={{
            display: 'flex',
            flexDirection: 'column',
            width: '100%',
          }}
        >
          {Array.isArray(this.props.value) &&
            this.props.value.map((value, idx) => {
              const path = [...this.props.path, String(idx)];
              const showItem = this.canShowActions(path);

              return (
                <div
                  style={{
                    display: 'flex',
                    alignItems: 'center',
                    width: '100%',
                    border: 'var(--border-color) solid 1px',
                    borderRadius: 6,
                    padding: 12,
                    marginBottom: 6,
                  }}
                  key={path}
                >
                  {!ItemRenderer &&
                    (readOnly ? (
                      <ReadOnlyField value={value} />
                    ) : (
                      <input
                        type="text"
                        className="form-control"
                        placeholder={props.placeholder}
                        title={props.help}
                        value={value}
                        onChange={(e) => {
                          const newArray = this.props.value ? [...this.props.value] : [];
                          newArray.splice(idx, 1, e.target.value);
                          this.props.onChange(newArray);
                        }}
                        style={{ width: '100%' }}
                        {...props}
                      />
                    ))}
                  {ItemRenderer && (
                    <ItemRenderer
                      embedded
                      fromArray
                      readOnly={readOnly}
                      breadcrumb={this.props.breadcrumb}
                      setBreadcrumb={this.props.setBreadcrumb}
                      useBreadcrumb={this.props.useBreadcrumb}
                      ngOptions={this.props.itemNgOptions || { spread: true }}
                      path={path}
                      flow={this.props.flow}
                      schema={this.props.schema}
                      components={this.props.components}
                      validation={this.props.validation}
                      setValidation={this.props.setValidation}
                      rootValue={this.props.rootValue}
                      rootOnChange={this.props.rootOnChange}
                      rawSchema={{
                        ...this.props.rawSchema,
                        collapsable: false,
                        noBorder: true,
                        noTitle: true,
                      }}
                      rawFlow={this.props.rawFlow}
                      value={value}
                      onChange={(e) => {
                        const newArray = this.props.value ? [...this.props.value] : [];
                        newArray.splice(idx, 1, e);
                        this.props.onChange(newArray);
                      }}
                      {...props}
                    />
                  )}
                  {showActions && !readOnly && (idx === 0 ? canDeleteFirstItem : true) && (
                    <button
                      type="button"
                      className="btn btn-sm btn-danger"
                      style={{ width: 42, marginLeft: 5 }}
                      onClick={(e) => {
                        const newArray = this.props.value ? [...this.props.value] : [];
                        newArray.splice(idx, 1);
                        this.props.onChange(newArray);
                      }}
                    >
                      <i className="fas fa-trash" />
                    </button>
                  )}
                </div>
              );
            })}
          {showActions && !readOnly && (
            <button
              type="button"
              className="btn btn-sm btn-primary float-end"
              style={{ width: 42, marginTop: 5 }}
              onClick={() => {
                let newArr = [...(this.props.value || [])];

                if (schema.of) {
                  return this.props.onChange([...newArr, '']);
                } else if (schema.itemRenderer) {
                  this.props.onChange([...newArr, this.defaultValues({}, schema.type)]);
                } else {
                  this.props.onChange([...newArr, customTemplate]);
                }
              }}
            >
              <i className="fas fa-plus-circle" />
            </button>
          )}
        </div>
      </LabelAndInput>
    );
  }
}

export class NgObjectRenderer extends Component {
  render() {
    const schema = this.props.schema;
    const props = schema.props || {};
    const readOnly = this.props.readOnly;
    const ItemRenderer =
      schema.itemRenderer || (this.props.rawSchema ? this.props.rawSchema.itemRenderer : undefined);

    const ngOptions = props.ngOptions || props.rawSchema?.props?.ngOptions || {};

    if (readOnly && Object.entries(this.props.value || {}).length === 0) return null;

    return (
      <LabelAndInput {...this.props}>
        {readOnly ? (
          <ReadOnlyField type="object" value={this.props.value || {}} />
        ) : (
          <ObjectInput
            ngOptions={{
              spread: true,
              ...ngOptions,
            }}
            bcryptable={props.bcryptable}
            label={null}
            placeholderKey={props.placeholderKey}
            placeholderValue={props.placeholderValue}
            value={this.props.value}
            onChange={(e) => {
              if (Object.keys(e || {}).length === 0) {
                this.props.onChange(null);
              } else {
                this.props.onChange(e);
              }
            }}
            itemRenderer={
              ItemRenderer
                ? (key, value, idx, onChangeKey, onChangeValue) => {
                    return (
                      <ItemRenderer
                        embedded
                        flow={this.props.flow}
                        schema={this.props.schema}
                        value={value}
                        key={`field${idx}`}
                        entry={[key, value]}
                        idx={idx}
                        onChangeKey={(key) => onChangeKey({ target: { value: key } })}
                        onChangeValue={(value) => onChangeValue({ target: { value } })}
                        onChange={(e) => {
                          const newObject = this.props.value ? { ...this.props.value } : {};
                          newObject[key] = e;
                          this.props.onChange(newObject);
                        }}
                        {...props}
                      />
                    );
                  }
                : null
            }
          />
        )}
      </LabelAndInput>
    );
  }
}

export class NgArraySelectRenderer extends Component {
  state = {};
  componentDidMount() {
    const schema = this.props.schema || {};
    const props = schema.props || {};
    if (props.optionsFrom) {
      this.setState({ loading: true }, () => {
        fetch(props.optionsFrom, {
          method: 'GET',
          credentials: 'include',
        })
          .then((r) => r.json())
          .then((r) => {
            this.setState({
              loading: false,
              options: r,
            });
          })
          .catch((e) => {
            this.setState({ loading: false });
          });
      });
    }
  }

  applyTransformer = (props, r) => {
    if (props.optionsTransformer) {
      if (isFunction(props.optionsTransformer)) return props.optionsTransformer(r || []);
      else
        return (r || []).map((item) => ({
          label: item[props.optionsTransformer.label],
          value: item[props.optionsTransformer.value],
        }));
    } else if ((r || []).length > 0 && r[0].label && r[0].value) {
      return r;
    } else return (r || []).map((rawValue) => ({ label: rawValue, value: rawValue }));
  };

  render() {
    const schema = this.props.schema || {};
    const props = schema.props || {};
    const readOnly = this.props.readOnly;

    const fullOptions = this.applyTransformer(
      props || this.props,
      this.state.options || props.options || []
    );
    const resolveOptionLabel = (raw) => {
      const match = fullOptions.find((o) => o && o.value === raw);
      return match ? match.label : raw;
    };

    if (readOnly) {
      return (
        <LabelAndInput {...this.props}>
          <ReadOnlyField
            value={(Array.isArray(this.props.value) ? this.props.value : []).map(
              resolveOptionLabel
            )}
          />
        </LabelAndInput>
      );
    }

    return (
      <LabelAndInput {...this.props}>
        <div style={{ display: 'flex', flexDirection: 'column', width: '100%' }}>
          {Array.isArray(this.props.value) &&
            this.props.value.map((value, idx) => {
              return (
                <div
                  className="d-flex justify-content-between align-items-center mb-1"
                  key={`${value}-${idx}`}
                >
                  <div style={{ width: '100%', flex: 1 }}>
                    <ReactSelectOverride
                      creatable={props.creatable}
                      name={`selector-${this.props.name}`}
                      value={value}
                      isLoading={this.state.loading}
                      disabled={props.disabled}
                      placeholder={props.placeholder}
                      optionRenderer={props.optionRenderer}
                      options={this.applyTransformer(
                        props || this.props,
                        this.state.options || props.options || []
                      )}
                      style={{ width: '100%' }}
                      onChange={(e) => {
                        const newArray = this.props.value ? [...this.props.value] : [];
                        newArray.splice(idx, 1, e || '');
                        this.props.onChange(newArray);
                      }}
                      components={{
                        IndicatorSeparator: () => null,
                      }}
                      styles={{
                        control: (baseStyles) => ({
                          ...baseStyles,
                          border: '1px solid var(--border-color)',
                          color: 'var(--text)',
                          backgroundColor: 'var(--bg-color_level2)',
                          boxShadow: 'none',
                        }),
                        menu: (baseStyles) => ({
                          ...baseStyles,
                          margin: 0,
                          borderTopLeftRadius: 0,
                          borderTopRightRadius: 0,
                          backgroundColor: 'var(--bg-color_level2)',
                          color: 'var(--text)',
                        }),
                        input: (provided) => ({
                          ...provided,
                          color: 'var(--text)',
                        }),
                        singleValue: (provided) => ({
                          ...provided,
                          color: 'var(--text)',
                        }),
                      }}
                    />
                  </div>
                  <button
                    type="button"
                    className="btn btn-sm btn-danger"
                    style={{ width: 42, marginLeft: 5, alignSelf: 'flex-start' }}
                    onClick={(e) => {
                      const newArray = this.props.value ? [...this.props.value] : [];
                      newArray.splice(idx, 1);
                      this.props.onChange(newArray);
                    }}
                  >
                    <i className="fas fa-trash" />
                  </button>
                </div>
              );
            })}
          <button
            type="button"
            className="btn btn-sm btn-primary float-end"
            style={{ width: 42, marginTop: 5 }}
            onClick={(e) => {
              const newArray = Array.isArray(this.props.value) ? [...this.props.value, ''] : [''];
              this.props.onChange(newArray);
            }}
          >
            <i className="fas fa-plus-circle" />
          </button>
        </div>
      </LabelAndInput>
    );
  }
}

export class NgObjectSelectRenderer extends Component {
  state = {};
  componentDidMount() {
    const schema = this.props.schema || {};
    const props = schema.props || {};
    if (props.optionsFrom) {
      this.setState({ loading: true }, () => {
        fetch(this.props.schema.props.optionsFrom, {
          method: 'GET',
          credentials: 'include',
        })
          .then((r) => r.json())
          .then((r) => {
            this.setState({ loading: false });
            if (props.optionsTransformer) {
              this.setState({ options: props.optionsTransformer(r) });
            } else {
              this.setState({ options: r });
            }
          })
          .catch((e) => {
            this.setState({ loading: false });
          });
      });
    }
  }
  render() {
    const schema = this.props.schema || {};
    const props = schema.props || {};
    const readOnly = this.props.readOnly;

    if (readOnly) {
      const options = this.state.options || props.options || [];
      const resolveOptionLabel = (raw) => {
        const match = (options || []).find((o) =>
          o && typeof o === 'object' ? o.value === raw : o === raw
        );
        if (!match) return raw;
        return typeof match === 'object' ? match.label : match;
      };
      const resolved = Object.entries(this.props.value || {}).reduce((acc, [k, v]) => {
        acc[k] = resolveOptionLabel(v);
        return acc;
      }, {});
      return (
        <LabelAndInput {...this.props}>
          <ReadOnlyField type="object" value={resolved} />
        </LabelAndInput>
      );
    }

    return (
      <LabelAndInput {...this.props}>
        <div style={{ display: 'flex', flexDirection: 'column', width: '100%' }}>
          {this.props.value &&
            Object.keys(this.props.value)
              .map((key) => [key, this.props.value[key]])
              .map((raw, idx) => {
                const [key, value] = raw;
                return (
                  <div
                    style={{
                      display: 'flex',
                      flexDirection: 'row',
                      justifyContent: 'space-between',
                      alignItems: 'center',
                      width: '100%',
                    }}
                  >
                    <input
                      type="text"
                      placeholder={props.placeholderKey}
                      title={props.help}
                      value={key}
                      onChange={(e) => {
                        const newObject = this.props.value ? { ...this.props.value } : {};
                        const old = newObject[key];
                        delete newObject[key];
                        newObject[e.target.value] = old;
                        this.props.onChange(newObject);
                      }}
                      style={{ width: '50%' }}
                      {...props}
                    />
                    <ReactSelectOverride
                      name={`selector-${this.props.name}`}
                      value={value}
                      isLoading={this.state.loading}
                      disabled={props.disabled}
                      placeholder={props.placeholder}
                      optionRenderer={props.optionRenderer}
                      options={this.state.options || props.options}
                      style={{ width: '100%' }}
                      onChange={(e) => {
                        const newObject = this.props.value ? { ...this.props.value } : {};
                        newObject[key] = e;
                        this.props.onChange(newObject);
                      }}
                    />
                    <button
                      type="button"
                      className="btn btn-sm btn-danger"
                      style={{ width: 42, marginLeft: 5 }}
                      onClick={(e) => {
                        const newObject = this.props.value ? { ...this.props.value } : {};
                        delete newObject[key];
                        this.props.onChange(newObject);
                      }}
                    >
                      <i className="fas fa-trash" />
                    </button>
                  </div>
                );
              })}
          <button
            type="button"
            className="btn btn-sm btn-primary float-end"
            style={{ width: 42, marginTop: 5 }}
            onClick={(e) => {
              const newObject = { ...this.props.value };
              newObject[''] = '';
              this.props.onChange(newObject);
            }}
          >
            <i className="fas fa-plus-circle" />
          </button>
        </div>
      </LabelAndInput>
    );
  }
}

export class NgSelectRenderer extends Component {
  state = {};
  componentDidMount() {
    this.fetchValues();
  }

  componentDidUpdate(prevProps) {
    if (prevProps.optionsFrom !== this.props.optionsFrom) {
      this.fetchValues();
    }
  }

  fetchValues = () => {
    const schema = this.props.schema || {};
    const props = schema.props || {};
    if (props.optionsFrom || this.props.optionsFrom) {
      this.setState({ loading: true }, () => {
        fetch(props.optionsFrom || this.props.optionsFrom, {
          method: 'GET',
          credentials: 'include',
        })
          .then((r) => r.json())
          .then((r) => {
            this.setState({
              loading: false,
              options: [...r, this.props.value].filter((f) => f),
            });
          })
          .catch((e) => {
            this.setState({ loading: false });
          });
      });
    }
  };

  applyTransformer = (props, r) => {
    if (props.optionsTransformer) {
      if (isFunction(props.optionsTransformer)) {
        return props.optionsTransformer(r || []);
      } else
        return (r || []).map((item) => ({
          label: item[props.optionsTransformer.label],
          value: item[props.optionsTransformer.value],
        }));
    } else if ((r || []).length > 0 && r[0].label && r[0].value) {
      return r;
    } else return (r || []).map((rawValue) => ({ label: rawValue, value: rawValue }));
  };

  render() {
    const schema = this.props.schema || {};
    const props = schema.props || this.props || {};
    const formatValue = props.formatValue;
    const readOnly = this.props.readOnly;
    const creatable = this.state.creatable || props.creatable || this.props.creatable;

    let components = this.props.components || {};

    if (props.noOptionsMessage) {
      components = {
        ...components,
        NoOptionsMessage: props.noOptionsMessage,
      };
    }

    const fullOptions = this.applyTransformer(
      props || this.props,
      this.state.options || props.options || this.props.options
    );

    const resolveOptionLabel = (raw) => {
      const match = fullOptions.find((o) => o && o.value === raw);
      return match ? match.label : raw;
    };
    const readOnlyValue = Array.isArray(this.props.value)
      ? this.props.value.map(resolveOptionLabel)
      : resolveOptionLabel(this.props.value);

    return (
      <LabelAndInput {...this.props}>
        {readOnly && <ReadOnlyField value={readOnlyValue} />}
        {!readOnly && (
          <ReactSelectOverride
            name={`selector-${this.props.name}`}
            creatable={creatable}
            value={formatValue ? formatValue(this.props.value) : this.props.value}
            isMulti={props.isMulti}
            isClearable={props.isClearable}
            isLoading={this.state.loading}
            disabled={props.disabled}
            placeholder={props.placeholder || this.props.placeholder}
            optionRenderer={props.optionRenderer}
            options={fullOptions}
            onChange={(e) => {
              if (creatable && !fullOptions.find((o) => o.value === e)) {
                this.setState({
                  options: [...fullOptions, e],
                });
              }
              this.props.onChange(e);
            }}
            components={{
              IndicatorSeparator: () => null,
              ...components,
            }}
            styles={{
              container: (baseStyles) => ({
                ...baseStyles,
                width: this.props.fromArray ? '100%' : null,
              }),
              control: (baseStyles) => ({
                ...baseStyles,
                border: '1px solid var(--border-color)',
                color: 'var(--text)',
                backgroundColor: 'var(--bg-color_level2)',
                boxShadow: 'none',
              }),
              menu: (baseStyles) => ({
                ...baseStyles,
                margin: 0,
                borderTopLeftRadius: 0,
                borderTopRightRadius: 0,
                backgroundColor: 'var(--bg-color_level2)',
                color: 'var(--text)',
              }),
              input: (provided) => ({
                ...provided,
                color: 'var(--text)',
              }),
              singleValue: (provided) => ({
                ...provided,
                color: 'var(--text)',
              }),
              ...(this.props.styles || {}),
            }}
          />
        )}
      </LabelAndInput>
    );
  }
}
